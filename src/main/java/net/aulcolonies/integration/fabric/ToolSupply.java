package net.aulcolonies.integration.fabric;

import net.aulcolonies.economy.NeedPolicy;
import net.aulcolonies.economy.ReservationLedger;
import net.aulcolonies.economy.TaskReservations;
import net.aulcolonies.village.Village;
import net.aulcolonies.warehouse.WarehouseJournal;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;

import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Predicate;

/**
 * Настоящий инструмент работника: берётся со склада под резерв {@code task:tool:<UUID>}, лежит в инвентаре жителя и
 * изнашивается за каждое действие ({@link #wear}). Сломанный инструмент исчезает, как у игрока. Нужен ли инструмент обязательно,
 * решает работа: пастуху без ножниц, каменотёсу без кирки и строителю дороги без лопаты работать нечем, лесоруб без топора рубит медленнее.
 */
final class ToolSupply {
    static final String OWNER_PREFIX = "task:tool:";

    /** Вид инструмента: что подходит и что заказывать по умолчанию (дешёвый вариант и вариант из булыжника). */
    enum Kind {
        AXE(stack -> stack.is(ItemTags.AXES), "minecraft:wooden_axe", "minecraft:stone_axe", "нет топора"),
        MINING_PICKAXE(stack -> stack.is(ItemTags.PICKAXES)
                && stack.isCorrectToolForDrops(net.minecraft.world.level.block.Blocks.IRON_ORE.defaultBlockState()),
                "minecraft:stone_pickaxe", "minecraft:stone_pickaxe", "нет кирки для руды"),
        PICKAXE(stack -> stack.is(ItemTags.PICKAXES), "minecraft:wooden_pickaxe", "minecraft:stone_pickaxe", "нет кирки"),
        SHEARS(stack -> stack.is(Items.SHEARS), "minecraft:shears", "minecraft:shears", "нет ножниц"),
        HOE(stack -> stack.is(ItemTags.HOES), "minecraft:wooden_hoe", "minecraft:stone_hoe", "нет мотыги"),
        /** Лопата строителя для дороги: трава и земля превращаются в тропу, износ — за каждый блок. */
        SHOVEL(stack -> stack.is(ItemTags.SHOVELS), "minecraft:wooden_shovel", "minecraft:stone_shovel", "нет лопаты");

        final Predicate<ItemStack> matches;
        final String basic;
        final String stone;
        /** Причина отметки «не добыть» (A30), когда работе нечем работать. */
        final String missing;

        Kind(Predicate<ItemStack> matches, String basic, String stone, String missing) {
            this.matches = matches;
            this.basic = basic;
            this.stone = stone;
            this.missing = missing;
        }

        /** Что заказать поселению: из булыжника, если его на складе хватает на рецепт, иначе простой вариант. */
        String order(Map<String, Long> stock) {
            return stock.getOrDefault("minecraft:cobblestone", 0L) >= 3 ? stone : basic;
        }

        boolean matches(String itemId) {
            var id = Identifier.tryParse(itemId);
            return id != null && BuiltInRegistries.ITEM.getOptional(id).map(item -> matches.test(new ItemStack(item))).orElse(false);
        }
    }

    enum Result { WALKING, TOOK, MISSING }

    private record ToolTask(ReservationLedger ledger, String owner) implements WarehouseWithdrawal.Task {
        @Override public String placeholder(String itemId) { return ""; }
    }

    private final Kind kind;
    private final WarehouseWithdrawal withdrawal = new WarehouseWithdrawal();
    private ToolTask task;
    private TreeMap<String, Long> wants = new TreeMap<>();

    ToolSupply(Kind kind) {
        this.kind = kind;
    }

    Kind kind() { return kind; }

    /** Инструмент в инвентаре жителя или {@link ItemStack#EMPTY}. */
    ItemStack held(Villager villager) {
        return held(villager, kind);
    }

    static ItemStack held(Villager villager, Kind kind) {
        var inventory = villager.getInventory();
        for (int slot = 0; slot < inventory.getContainerSize(); slot++) {
            var stack = inventory.getItem(slot);
            if (!stack.isEmpty() && kind.matches.test(stack)) return stack;
        }
        return ItemStack.EMPTY;
    }

    /**
     * Начинает поход на склад за одним инструментом, если свободный (без чужих резервов) инструмент есть.
     * {@code false} — брать нечего: работа решает сама, ждать или работать без инструмента.
     */
    boolean start(ServerLevel level, Villager villager, Village village, WarehouseJournal warehouses, ReservationLedger ledger,
                  Set<BlockPos> skip) {
        if (!warehouses.writable()) return false;
        task = new ToolTask(ledger, OWNER_PREFIX + villager.getUUID());
        var stock = VillageEconomy.stockById(WarehouseStock.read(level, village, warehouses));
        String item = null;
        for (var entry : new TreeMap<>(stock).entrySet()) {
            if (entry.getValue() <= 0 || !kind.matches(entry.getKey())) continue;
            if (entry.getValue() - TaskReservations.reservedByOthers(ledger, task.owner(), "", entry.getKey()) <= 0) continue;
            item = entry.getKey();
            break;
        }
        if (item == null) {
            release();
            return false;
        }
        wants = new TreeMap<>(Map.of(item, 1L));
        TaskReservations.sync(ledger, task.owner(), NeedPolicy.CONSTRUCTION_PRIORITY, wants, stock, ignored -> "");
        if (withdrawal.start(level, villager, village, warehouses, task, wants, skip)) return true;
        release();
        return false;
    }

    Result tick(ServerLevel level, Villager villager, Village village, WarehouseJournal warehouses) {
        if (task == null) return Result.MISSING;
        var result = withdrawal.tick(level, villager, village, warehouses, task, wants);
        return switch (result) {
            case WALKING -> Result.WALKING;
            case TOOK, NOTHING, FAILED -> {
                release();
                yield held(villager).isEmpty() ? Result.MISSING : Result.TOOK;
            }
        };
    }

    /** Снимает резерв и цель похода; взятый инструмент остаётся у жителя. */
    void release() {
        if (task != null) task.ledger().releaseOwner(task.owner());
        withdrawal.clear();
        wants = new TreeMap<>();
    }

    /** Износ на одно действие; сломанный инструмент исчезает из инвентаря. */
    static void wear(ServerLevel level, Villager villager, ItemStack tool) {
        if (tool.isEmpty() || !tool.isDamageableItem()) return;
        tool.hurtAndBreak(1, level, null, item -> {});
        villager.getInventory().setChanged();
    }
}
