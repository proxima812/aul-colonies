package net.aulcolonies.integration.fabric;

import net.aulcolonies.citizen.CitizenRoles;
import net.aulcolonies.citizen.Profession;
import net.aulcolonies.economy.NeedPolicy;
import net.aulcolonies.economy.PriorityTable;
import net.aulcolonies.economy.Request;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Снаряжение боевых ролей по уровням (M4): броня в слотах жителя, выбор лучшего, починка и нормы для плана запросов.
 * Уровни — кожа → медь → кольчуга → железо → алмаз → незерит; уровень комплекта — самый слабый надетый кусок брони,
 * его видно в теге ({@link #label}). Броня лежит в настоящих слотах жителя ({@code HEAD}, {@code CHEST}, {@code LEGS},
 * {@code FEET}): защиту считает ванильный атрибут {@code ARMOR}, износ — {@code VillagerArmorWearMixin}, при гибели
 * броня выпадает целиком ({@code setGuaranteedDrop}). Ванильный клиент броню жителя не рисует.
 *
 * <p>Изготовление: план запросов держит нормы меча воина и брони каждого бойца по лучшему уровню, на который у склада
 * есть материал ({@link #requests}); комплект делает ремесленник по рецептам игры. Кольчугу и незерит изготовить нельзя
 * (у кольчуги нет рецепта, незерит — кузнечный стол): их приносит игрок, и боец берёт их со склада, как любые другие.
 */
final class CombatGear {
    private CombatGear() {}

    /** Уровни брони, слабые первыми. {@code material} — из чего ремесленник делает кусок; {@code null} — изготовить нельзя. */
    enum Tier {
        LEATHER("leather", "кожа", "Leather", "minecraft:leather", null,
                Items.LEATHER_HELMET, Items.LEATHER_CHESTPLATE, Items.LEATHER_LEGGINGS, Items.LEATHER_BOOTS),
        COPPER("copper", "медь", "Copper", "minecraft:copper_ingot", "minecraft:raw_copper",
                Items.COPPER_HELMET, Items.COPPER_CHESTPLATE, Items.COPPER_LEGGINGS, Items.COPPER_BOOTS),
        CHAINMAIL("chainmail", "кольчуга", "Chainmail", null, null,
                Items.CHAINMAIL_HELMET, Items.CHAINMAIL_CHESTPLATE, Items.CHAINMAIL_LEGGINGS, Items.CHAINMAIL_BOOTS),
        IRON("iron", "железо", "Iron", "minecraft:iron_ingot", "minecraft:raw_iron",
                Items.IRON_HELMET, Items.IRON_CHESTPLATE, Items.IRON_LEGGINGS, Items.IRON_BOOTS),
        DIAMOND("diamond", "алмаз", "Diamond", "minecraft:diamond", null,
                Items.DIAMOND_HELMET, Items.DIAMOND_CHESTPLATE, Items.DIAMOND_LEGGINGS, Items.DIAMOND_BOOTS),
        NETHERITE("netherite", "незерит", "Netherite", null, null,
                Items.NETHERITE_HELMET, Items.NETHERITE_CHESTPLATE, Items.NETHERITE_LEGGINGS, Items.NETHERITE_BOOTS);

        final String id;
        final String russian;
        final String english;
        /** Материал рецепта; {@code null} — уровень не изготавливается. */
        final String material;
        /** Сырьё, из которого плавильщик делает материал; засчитывается в запас материала. */
        final String raw;
        private final Map<EquipmentSlot, Item> pieces = new EnumMap<>(EquipmentSlot.class);

        Tier(String id, String russian, String english, String material, String raw, Item head, Item chest, Item legs, Item feet) {
            this.id = id;
            this.russian = russian;
            this.english = english;
            this.material = material;
            this.raw = raw;
            pieces.put(EquipmentSlot.HEAD, head);
            pieces.put(EquipmentSlot.CHEST, chest);
            pieces.put(EquipmentSlot.LEGS, legs);
            pieces.put(EquipmentSlot.FEET, feet);
        }

        Item piece(EquipmentSlot slot) { return pieces.get(slot); }

        String translationKey() { return "gear.aul_colonies." + id; }
    }

    /** Слоты брони в порядке заказа: самые дорогие и защищающие первыми. */
    static final List<EquipmentSlot> SLOTS = List.of(EquipmentSlot.CHEST, EquipmentSlot.LEGS, EquipmentSlot.HEAD, EquipmentSlot.FEET);
    /** Материала на кусок брони по рецепту игры. */
    private static final Map<EquipmentSlot, Integer> COST = Map.of(EquipmentSlot.HEAD, 5, EquipmentSlot.CHEST, 8,
            EquipmentSlot.LEGS, 7, EquipmentSlot.FEET, 4);
    /** Материала на меч. */
    private static final int SWORD_COST = 2;
    /** Мечи по материалу: какой меч заказывать, если на складе есть материал этого уровня. */
    private static final List<Map.Entry<Tier, Item>> SWORDS = List.of(Map.entry(Tier.DIAMOND, Items.DIAMOND_SWORD),
            Map.entry(Tier.IRON, Items.IRON_SWORD), Map.entry(Tier.COPPER, Items.COPPER_SWORD));
    /** Кусок изношен, если осталось меньше этой доли прочности: боец чинит его материалом со склада. */
    static final double WORN = 0.25;
    /** Одна единица материала чинит четверть прочности, как на наковальне. */
    private static final int REPAIR_PARTS = 4;
    private static final Map<Item, Tier> TIERS = new HashMap<>();

    static {
        for (var tier : Tier.values()) for (var slot : SLOTS) TIERS.put(tier.piece(slot), tier);
    }

    /** Уровень куска брони; пусто — не броня уровней (пустой слот, черепаший шлем, золото). */
    static Optional<Tier> tier(ItemStack stack) {
        return stack.isEmpty() ? Optional.empty() : Optional.ofNullable(TIERS.get(stack.getItem()));
    }

    /** Кусок брони уровней для этого слота. */
    static boolean armor(ItemStack stack) {
        return tier(stack).isPresent();
    }

    private static int rank(ItemStack stack) {
        return tier(stack).map(Enum::ordinal).orElse(-1);
    }

    /** Слот куска брони уровней; пусто — не броня. */
    static Optional<EquipmentSlot> slot(ItemStack stack) {
        var tier = tier(stack).orElse(null);
        if (tier == null) return Optional.empty();
        for (var slot : SLOTS) if (tier.piece(slot) == stack.getItem()) return Optional.of(slot);
        return Optional.empty();
    }

    /**
     * Надевает из инвентаря лучшую броню по слотам: кусок более высокого уровня заменяет надетый, снятый кладётся на его
     * место в инвентаре и потом уходит на склад. Возвращает, изменилось ли надетое. Дёшево: 4 слота × инвентарь жителя.
     */
    static boolean equip(Villager villager) {
        var inventory = villager.getInventory();
        boolean changed = false;
        for (int index = 0; index < inventory.getContainerSize(); index++) {
            var stack = inventory.getItem(index);
            var slot = slot(stack).orElse(null);
            if (slot == null) continue;
            var worn = villager.getItemBySlot(slot);
            if (rank(stack) <= rank(worn)) continue;
            villager.setItemSlot(slot, stack.split(1));
            villager.setGuaranteedDrop(slot);
            if (!worn.isEmpty()) {
                if (inventory.getItem(index).isEmpty()) inventory.setItem(index, worn);
                else stow(villager, worn);
            }
            changed = true;
        }
        if (changed) inventory.setChanged();
        return changed;
    }

    /** ID кусков брони для слота выше уровня надетого, лучшие первыми; для похода на склад за улучшением. */
    static List<String> upgrades(Villager villager, EquipmentSlot slot) {
        int worn = rank(villager.getItemBySlot(slot));
        var result = new ArrayList<String>();
        for (int index = Tier.values().length - 1; index > worn; index--) result.add(id(Tier.values()[index].piece(slot)));
        return result;
    }

    /** Броня снимается в инвентарь (житель больше не боец): её сдаст общий шаг смены роли; что не влезло — падает рядом. */
    static void unequip(Villager villager) {
        for (var slot : SLOTS) {
            var worn = villager.getItemBySlot(slot);
            if (!armor(worn)) continue;
            villager.setItemSlot(slot, ItemStack.EMPTY);
            stow(villager, worn);
        }
    }

    private static void stow(Villager villager, ItemStack stack) {
        var rest = villager.getInventory().addItem(stack);
        if (!rest.isEmpty() && villager.level() instanceof ServerLevel level) villager.spawnAtLocation(level, rest);
        villager.getInventory().setChanged();
    }

    /** Изношен ли кусок: прочности осталось меньше {@link #WORN}. */
    static boolean worn(ItemStack stack) {
        return !stack.isEmpty() && stack.isDamageableItem() && stack.getMaxDamage() - stack.getDamageValue() < stack.getMaxDamage() * WORN;
    }

    /** Самый изношенный кусок бойца — надетая броня или оружие роли; пусто — чинить нечего. */
    static ItemStack mostWorn(Villager villager, ItemStack weapon) {
        ItemStack worst = ItemStack.EMPTY;
        double worstLeft = Double.MAX_VALUE;
        var candidates = new ArrayList<ItemStack>();
        for (var slot : SLOTS) candidates.add(villager.getItemBySlot(slot));
        candidates.add(weapon);
        for (var stack : candidates) {
            if (!worn(stack) || repairIds(stack).isEmpty()) continue;
            double left = (stack.getMaxDamage() - stack.getDamageValue()) / (double) stack.getMaxDamage();
            if (left < worstLeft) {
                worst = stack;
                worstLeft = left;
            }
        }
        return worst;
    }

    /** ID материалов починки куска (компонент {@code REPAIRABLE}): кожа, слитки, алмазы, доски. */
    static List<String> repairIds(ItemStack stack) {
        var repairable = stack.get(DataComponents.REPAIRABLE);
        if (repairable == null) return List.of();
        return repairable.items().stream().map(holder -> id(holder.value())).sorted().toList();
    }

    /** Сколько единиц материала вернёт куску полную прочность (единица чинит четверть). */
    static int repairUnits(ItemStack stack) {
        int part = Math.max(1, stack.getMaxDamage() / REPAIR_PARTS);
        return Math.max(1, (stack.getDamageValue() + part - 1) / part);
    }

    /**
     * Чинит изношенные куски материалом из инвентаря: единица материала возвращает четверть прочности, как на наковальне,
     * но без опыта и без наковальни. Возвращает, было ли что-то починено.
     */
    static boolean repair(Villager villager, ItemStack weapon) {
        var inventory = villager.getInventory();
        boolean repaired = false;
        var candidates = new ArrayList<ItemStack>();
        for (var slot : SLOTS) candidates.add(villager.getItemBySlot(slot));
        candidates.add(weapon);
        for (var stack : candidates) {
            if (!worn(stack)) continue;
            var repairable = stack.get(DataComponents.REPAIRABLE);
            if (repairable == null) continue;
            int part = Math.max(1, stack.getMaxDamage() / REPAIR_PARTS);
            for (int index = 0; index < inventory.getContainerSize() && stack.isDamaged(); index++) {
                var material = inventory.getItem(index);
                while (!material.isEmpty() && repairable.isValidRepairItem(material) && stack.isDamaged()) {
                    stack.setDamageValue(Math.max(0, stack.getDamageValue() - part));
                    material.shrink(1);
                    repaired = true;
                }
            }
        }
        if (repaired) inventory.setChanged();
        return repaired;
    }

    /** Строка уровня для тега бойца: «железо» за полный комплект, «железо 3/4» за неполный; пусто — брони нет. */
    static Optional<Component> label(Villager villager) {
        Tier weakest = null;
        int pieces = 0;
        for (var slot : SLOTS) {
            var tier = tier(villager.getItemBySlot(slot)).orElse(null);
            if (tier == null) continue;
            pieces++;
            if (weakest == null || tier.ordinal() < weakest.ordinal()) weakest = tier;
        }
        if (weakest == null) return Optional.empty();
        var text = Component.translatableWithFallback(weakest.translationKey(), weakest.english).copy();
        if (pieces < SLOTS.size()) text.append(" " + pieces + "/" + SLOTS.size());
        return Optional.of(text);
    }

    /**
     * Нормы снаряжения для плана запросов (M4). Меч воина: пока воинов с мечом меньше желаемого числа
     * ({@link net.aulcolonies.citizen.WorkforcePlanner#warriors} без верха по оружию, но не больше квоты), склад держит
     * свободный меч — иначе спрос на воинов, ограниченный оружием, никогда бы не вырос. Броня: для каждого бойца
     * (жителя боевой роли) и слота, где надето хуже целевого уровня. Целевой уровень — лучший, на который хватает
     * материала на складе и в начатых партиях ({@code materials}): алмаз → железо → медь → кожа; меч — алмаз → железо →
     * медь, иначе каменный или деревянный, как инструменты. Материал распределяется по очереди (меч, затем нагрудник,
     * поножи, шлем, ботинки), поэтому заказ не превышает того, что есть. Нормы — {@code need:combat/<предмет>}.
     */
    static List<Request> requests(List<Villager> residents, int wantedWarriors, Map<String, Long> stock, Map<String, Long> materials,
                                  PriorityTable priorities) {
        var budget = new HashMap<String, Long>();
        for (var tier : Tier.values()) {
            if (tier.material == null) continue;
            long amount = materials.getOrDefault(tier.material, 0L) + (tier.raw == null ? 0 : materials.getOrDefault(tier.raw, 0L));
            budget.put(tier.material, amount);
        }
        var result = new ArrayList<Request>();
        sword(residents, wantedWarriors, stock, budget, priorities).ifPresent(result::add);
        var fighters = residents.stream().filter(villager -> CitizenCombat.style(villager).isPresent()).toList();
        if (fighters.isEmpty()) return result;
        for (var slot : SLOTS) {
            for (int index = Tier.values().length - 1; index >= 0; index--) {
                var tier = Tier.values()[index];
                if (tier.material == null) continue;
                long lacking = fighters.stream().filter(villager -> rank(villager.getItemBySlot(slot)) < tier.ordinal()).count();
                long stocked = 0;
                for (int better = tier.ordinal(); better < Tier.values().length; better++) {
                    stocked += stock.getOrDefault(id(Tier.values()[better].piece(slot)), 0L);
                }
                long missing = lacking - stocked;
                if (missing <= 0) break;
                long affordable = budget.getOrDefault(tier.material, 0L) / COST.get(slot);
                if (affordable <= 0) continue;
                long count = Math.min(missing, affordable);
                budget.merge(tier.material, -count * COST.get(slot), Long::sum);
                var item = id(tier.piece(slot));
                // Норма — запас именно этого предмета: что уже лежит, плюс недостающее.
                result.add(NeedPolicy.combat(item, stock.getOrDefault(item, 0L) + count, priorities));
                break;
            }
        }
        return result;
    }

    /** Норма меча воина: недостающие мечи, лучший уровень по материалу. */
    private static Optional<Request> sword(List<Villager> residents, int wanted, Map<String, Long> stock, Map<String, Long> budget,
                                           PriorityTable priorities) {
        if (wanted <= 0) return Optional.empty();
        var style = MeleeStyle.INSTANCE;
        long armed = residents.stream().filter(villager -> CitizenRoles.get(villager).orElse(null) == Profession.WARRIOR
                && style.armed(villager)).count();
        long stocked = 0;
        for (var id : style.gearIds()) stocked += stock.getOrDefault(id, 0L);
        long missing = wanted - armed - stocked;
        if (missing <= 0) return Optional.empty();
        String item = null;
        for (var entry : SWORDS) {
            var material = entry.getKey().material;
            if (budget.getOrDefault(material, 0L) < SWORD_COST * missing) continue;
            budget.merge(material, -SWORD_COST * missing, Long::sum);
            item = id(entry.getValue());
            break;
        }
        if (item == null) item = stock.getOrDefault("minecraft:cobblestone", 0L) > 0 ? id(Items.STONE_SWORD) : id(Items.WOODEN_SWORD);
        return Optional.of(NeedPolicy.combat(item, stock.getOrDefault(item, 0L) + missing, priorities));
    }

    static String id(Item item) {
        return BuiltInRegistries.ITEM.getKey(item).toString();
    }
}
