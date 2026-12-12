package net.aulcolonies.integration.fabric;

import com.mojang.serialization.Codec;
import net.aulcolonies.core.ModBootstrap;
import net.aulcolonies.core.ModConstants;
import net.aulcolonies.village.Reputation;
import net.aulcolonies.village.Village;
import net.aulcolonies.village.VillageId;
import net.aulcolonies.village.VillageLocation;
import net.aulcolonies.village.VillageNames;
import net.fabricmc.fabric.api.attachment.v1.AttachmentRegistry;
import net.fabricmc.fabric.api.attachment.v1.AttachmentType;
import net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.event.player.AttackEntityCallback;
import net.fabricmc.fabric.api.event.player.UseBlockCallback;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.minecraft.ChatFormatting;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.Container;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.ai.gossip.GossipType;
import net.minecraft.world.entity.animal.golem.IronGolem;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.block.Blocks;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Репутация игрока у каждой деревни (P6). Хранится у игрока во вложении Fabric Data Attachment ({@code поселение → очки}),
 * переживает смерть и рестарт; схема сохранений мода не меняется. События: удар и убийство жителя или голема на территории
 * (первый удар — предупреждение), убийство враждебного моба на территории, сделки прилавка, кража со склада и подарок
 * складу. Кража определяется при закрытии сундука склада: что пропало из сундука и появилось у игрока; вернуть взятое
 * можно в течение {@link Reputation#GRACE_TICKS} тиков. Изменения передаются жителям территории ванильными сплетнями.
 *
 * <p>G8: сдача по заказу даёт репутацию соразмерно стоимости ({@link Reputation#contribution}); без вклада репутация
 * медленно убывает к нулю ({@link Reputation#decayed}). Убывание считается лениво при чтении от дня во вложении
 * {@link #SINCE}, поэтому не нужен обход игроков, а офлайн-игрок теряет репутацию так же, как онлайн.
 */
public final class VillageReputation {
    public static final AttachmentType<Map<String, Integer>> TYPE = AttachmentRegistry.create(
            Identifier.fromNamespaceAndPath(ModConstants.MOD_ID, "reputation"),
            builder -> builder.persistent(Codec.unboundedMap(Codec.STRING, Codec.INT)).copyOnDeath());
    private static final int CHECK_INTERVAL = 20;
    private static final int GOSSIP_LISTENERS = 16;

    private record Key(UUID player, VillageId village) {}

    private record Snapshot(VillageId village, ServerLevel level, WarehouseContainers.Pair pair, Map<String, Long> chest,
                            Map<String, Long> inventory) {}

    private record Pending(double value, long deadline) {}

    private static final Map<UUID, Snapshot> OPEN = new HashMap<>();
    private static final Map<Key, Pending> PENDING = new HashMap<>();
    private static final Map<Key, Long> WARNED = new HashMap<>();
    private static int ticks;

    private VillageReputation() {}

    /** Регистрирует тип вложения до загрузки миров. */
    public static void initialize() {}

    /**
     * День отсчёта убывания репутации (G8) у каждой деревни: день последнего вклада, а после потери — с сохранённым простоем
     * ({@link Reputation#since}). Отдельное вложение, чтобы {@link #TYPE} из миров P6 читалось как прежде; нет записи —
     * убывания нет, пока игрок не зайдёт на сервер ({@link #startDecay}) или репутация не изменится.
     */
    public static final AttachmentType<Map<String, Long>> SINCE = AttachmentRegistry.create(
            Identifier.fromNamespaceAndPath(ModConstants.MOD_ID, "reputation_since"),
            builder -> builder.persistent(Codec.unboundedMap(Codec.STRING, Codec.LONG)).copyOnDeath());

    private static long today(Player player) {
        return player.level().getGameTime() / VillageGovernance.DAY_TICKS;
    }

    /** Текущая репутация с учётом убывания без вклада (G8); сохранённое значение меняется только в {@link #add}. */
    public static int get(Player player, VillageId village) {
        var key = village.value().toString();
        int stored = player.getAttachedOrElse(TYPE, Map.of()).getOrDefault(key, 0);
        var since = player.getAttachedOrElse(SINCE, Map.of()).get(key);
        return since == null ? stored : Reputation.decayed(stored, today(player) - since);
    }

    /** Репутация из миров до G8 начинает убывать со дня первого входа игрока после обновления. */
    private static void startDecay(ServerPlayer player) {
        var scores = player.getAttachedOrElse(TYPE, Map.of());
        var since = player.getAttachedOrElse(SINCE, Map.<String, Long>of());
        if (since.keySet().containsAll(scores.keySet())) return;
        var next = new HashMap<>(since);
        long today = today(player);
        for (var key : scores.keySet()) next.putIfAbsent(key, today);
        player.setAttached(SINCE, Map.copyOf(next));
    }

    /**
     * Меняет репутацию, сообщает игроку строкой над хотбаром и рассказывает жителям территории. Сначала закрепляет убывание
     * на сегодня; рост — вклад — начинает отсчёт убывания заново (G8).
     */
    public static void add(ServerPlayer player, ServerLevel level, Village village, int delta, String why) {
        if (delta == 0) return;
        var key = village.id().value().toString();
        long today = today(player);
        var scores = new HashMap<>(player.getAttachedOrElse(TYPE, Map.of()));
        var since = new HashMap<>(player.getAttachedOrElse(SINCE, Map.<String, Long>of()));
        int stored = scores.getOrDefault(key, 0);
        int before = get(player, village.id());
        int after = Reputation.clamp((long) before + delta);
        long previous = since.getOrDefault(key, today);
        long start = Reputation.since(previous, today, delta);
        if (after == stored && start == previous && since.containsKey(key)) return;
        scores.put(key, after);
        since.put(key, start);
        player.setAttached(TYPE, Map.copyOf(scores));
        player.setAttached(SINCE, Map.copyOf(since));
        if (after == before) return;
        var standing = Reputation.standing(after);
        boolean ru = PlayerText.russian(player);
        player.displayClientMessage(Component.literal(PlayerText.village(player, village.id()) + (ru ? ": репутация " : ": reputation ")
                + (delta > 0 ? "+" : "") + delta + " (" + why + ") — " + standing.label(ru))
                .withStyle(delta > 0 ? ChatFormatting.GREEN : ChatFormatting.RED), true);
        var type = delta > 0 ? GossipType.MINOR_POSITIVE : GossipType.MINOR_NEGATIVE;
        var listeners = CitizenController.residents(level, village);
        for (var villager : listeners.subList(0, Math.min(GOSSIP_LISTENERS, listeners.size()))) {
            villager.getGossips().add(player.getUUID(), type, Math.abs(delta) * 2);
        }
    }

    public static void register(ModBootstrap bootstrap) {
        AttackEntityCallback.EVENT.register((player, world, hand, entity, hit) -> {
            if (world instanceof ServerLevel level && player instanceof ServerPlayer attacker && !attacker.isSpectator()
                    && (entity instanceof Villager || entity instanceof IronGolem)) {
                village(bootstrap, level, entity.blockPosition()).ifPresent(village -> hit(attacker, level, village));
            }
            return InteractionResult.PASS;
        });
        ServerLivingEntityEvents.AFTER_DEATH.register((entity, source) -> {
            if (!(entity.level() instanceof ServerLevel level) || !(source.getEntity() instanceof ServerPlayer killer)) return;
            var village = village(bootstrap, level, entity.blockPosition());
            if (village.isEmpty()) return;
            if (entity instanceof Villager) add(killer, level, village.get(), Reputation.KILL_VILLAGER, PlayerText.t(killer, "убит житель", "villager killed"));
            else if (entity instanceof IronGolem) add(killer, level, village.get(), Reputation.KILL_GOLEM, PlayerText.t(killer, "убит голем", "golem killed"));
            else if (entity instanceof Enemy) add(killer, level, village.get(), Reputation.KILL_MONSTER, PlayerText.t(killer, "защита деревни", "defending the village"));
        });
        UseBlockCallback.EVENT.register((player, world, hand, hit) -> {
            if (!(world instanceof ServerLevel level) || hand != InteractionHand.MAIN_HAND || player.isSpectator()
                    || !(player instanceof ServerPlayer viewer)) return InteractionResult.PASS;
            if (player.isShiftKeyDown() && !player.getMainHandItem().isEmpty()) return InteractionResult.PASS;
            var pos = hit.getBlockPos();
            if (!level.getBlockState(pos).is(Blocks.CHEST)) return InteractionResult.PASS;
            VillageMarket.pairAt(bootstrap, level, pos).ifPresent(found -> {
                var container = found.storage().open(level, found.pair()).container();
                if (container != null) {
                    OPEN.put(viewer.getUUID(), new Snapshot(found.village().id(), level, found.pair(), count(container), count(viewer.getInventory())));
                }
            });
            return InteractionResult.PASS;
        });
        ServerPlayConnectionEvents.JOIN.register((handler, sender, server) -> startDecay(handler.getPlayer()));
        ServerTickEvents.END_SERVER_TICK.register(server -> tick(bootstrap, server));
        ServerLifecycleEvents.SERVER_STOPPED.register(server -> { OPEN.clear(); PENDING.clear(); WARNED.clear(); });
    }

    /**
     * Перенос между складом и игроком по команде (кредит P13): если у игрока есть незакрытый снимок сундука, сдвигает в нём
     * инвентарь на перенесённое ({@code toPlayer > 0} — игрок получил, {@code < 0} — отдал), чтобы перенос не засчитался
     * при закрытии сундука ни кражей, ни подарком, ни пополнением счёта.
     */
    static void transferred(UUID player, String item, long toPlayer) {
        if (toPlayer == 0) return;
        OPEN.computeIfPresent(player, (id, snapshot) -> {
            var inventory = new HashMap<>(snapshot.inventory());
            inventory.merge(item, toPlayer, Long::sum);
            return new Snapshot(snapshot.village(), snapshot.level(), snapshot.pair(), snapshot.chest(), inventory);
        });
    }

    private static void hit(ServerPlayer attacker, ServerLevel level, Village village) {
        var key = new Key(attacker.getUUID(), village.id());
        long now = level.getGameTime();
        var warned = WARNED.get(key);
        if (warned == null || now - warned >= Reputation.WARNING_COOLDOWN) {
            WARNED.put(key, now);
            attacker.displayClientMessage(Component.literal(PlayerText.village(attacker, village.id()) + PlayerText.t(attacker,
                    ": жители простили удар как случайность. Следующий испортит отношения.",
                    ": the villagers took the hit as an accident. The next one will spoil relations.")).withStyle(ChatFormatting.GOLD), true);
            return;
        }
        add(attacker, level, village, Reputation.HIT, PlayerText.t(attacker, "удар жителя", "hitting a villager"));
        // G17: удар игрока-члена другой фракции портит отношения фракций.
        VillageDiplomacy.playerDeed(attacker, village, net.aulcolonies.governance.Relation.Cause.AGGRESSION, net.aulcolonies.governance.Diplomacy.HIT);
    }

    private static void tick(ModBootstrap bootstrap, MinecraftServer server) {
        if (++ticks < CHECK_INTERVAL) return;
        ticks = 0;
        var session = bootstrap.session(server);
        if (session.isEmpty()) return;
        long now = server.overworld().getGameTime();
        for (var entry : Map.copyOf(OPEN).entrySet()) {
            var player = server.getPlayerList().getPlayer(entry.getKey());
            if (player != null && player.containerMenu != player.inventoryMenu) continue;
            OPEN.remove(entry.getKey());
            if (player == null) continue;
            var snapshot = entry.getValue();
            var owner = session.get().villages().find(snapshot.village());
            if (owner.isEmpty() || !session.get().warehouses().writable()) continue;
            var storage = WarehouseContainers.forVillage(owner.get(), session.get().warehouses());
            var container = storage.open(snapshot.level(), snapshot.pair()).container();
            if (container == null) continue;
            var chestNow = count(container);
            var inventoryNow = count(player.getInventory());
            double value = balance(snapshot, chestNow, inventoryNow);
            // Изумруды — деньги игрока в деревне (P8): положенные зачисляются на счёт, взятые сначала списываются с него.
            long emeralds = moved(snapshot, chestNow, inventoryNow, net.aulcolonies.economy.MarketPlan.EMERALD);
            if (emeralds > 0) {
                int account = PlayerHousing.adjust(player, snapshot.village(), (int) Math.min(Integer.MAX_VALUE, emeralds));
                player.displayClientMessage(Component.literal(PlayerText.village(player, snapshot.village()) + PlayerText.t(player,
                        ": на счёт зачислено " + emeralds + " изумрудов, всего " + account,
                        ": " + emeralds + " emeralds credited, balance " + account)).withStyle(ChatFormatting.GREEN), true);
            } else if (emeralds < 0) {
                int covered = (int) Math.min(-emeralds, PlayerHousing.balance(player, snapshot.village()));
                if (covered > 0) PlayerHousing.adjust(player, snapshot.village(), -covered);
                long stolen = -emeralds - covered;
                if (stolen > 0) value -= Reputation.value(stolen, 64);
            }
            if (Math.abs(value) < 1e-9) continue;
            var key = new Key(player.getUUID(), snapshot.village());
            var pending = PENDING.get(key);
            PENDING.put(key, new Pending((pending == null ? 0 : pending.value()) + value,
                    pending == null ? now + Reputation.GRACE_TICKS : pending.deadline()));
            if (value < 0 && (pending == null || pending.value() >= 0)) {
                player.displayClientMessage(Component.literal(PlayerText.village(player, snapshot.village()) + PlayerText.t(player,
                        ": это вещи деревни. Верните их в склад за 30 секунд, иначе это кража.",
                        ": these belong to the village. Return them within 30 seconds or it is theft.")).withStyle(ChatFormatting.GOLD), true);
            }
        }
        for (var entry : Map.copyOf(PENDING).entrySet()) {
            if (now < entry.getValue().deadline()) continue;
            PENDING.remove(entry.getKey());
            var player = server.getPlayerList().getPlayer(entry.getKey().player());
            var village = session.get().villages().find(entry.getKey().village());
            if (player == null || village.isEmpty() || !(player.level() instanceof ServerLevel level)) continue;
            int delta = Reputation.settle(entry.getValue().value());
            add(player, level, village.get(), delta, delta < 0 ? PlayerText.t(player, "кража со склада", "theft from the warehouse")
                    : PlayerText.t(player, "подарок деревне", "gift to the village"));
            // G17: подарок и кража игрока-члена другой фракции меняют отношения фракций.
            VillageDiplomacy.stash(player, village.get(), delta);
        }
    }

    /** Чистая стоимость: что игрок положил в сундук минус что взял, только встречные изменения сундука и инвентаря. */
    private static double balance(Snapshot snapshot, Map<String, Long> chest, Map<String, Long> inventory) {
        var items = new java.util.HashSet<>(snapshot.chest().keySet());
        items.addAll(chest.keySet());
        double value = 0;
        for (var item : items) {
            if (item.equals(net.aulcolonies.economy.MarketPlan.EMERALD)) continue;
            long chestDelta = chest.getOrDefault(item, 0L) - snapshot.chest().getOrDefault(item, 0L);
            long playerDelta = inventory.getOrDefault(item, 0L) - snapshot.inventory().getOrDefault(item, 0L);
            int stack = VillageMarket.maxStack(item);
            if (chestDelta < 0 && playerDelta > 0) value -= Reputation.value(Math.min(-chestDelta, playerDelta), stack);
            else if (chestDelta > 0 && playerDelta < 0) value += Reputation.value(Math.min(chestDelta, -playerDelta), stack);
        }
        return value;
    }

    /** Сколько предмета игрок переложил в сундук (плюс) или взял из него (минус): только встречные изменения. */
    private static long moved(Snapshot snapshot, Map<String, Long> chest, Map<String, Long> inventory, String item) {
        long chestDelta = chest.getOrDefault(item, 0L) - snapshot.chest().getOrDefault(item, 0L);
        long playerDelta = inventory.getOrDefault(item, 0L) - snapshot.inventory().getOrDefault(item, 0L);
        if (chestDelta > 0 && playerDelta < 0) return Math.min(chestDelta, -playerDelta);
        if (chestDelta < 0 && playerDelta > 0) return -Math.min(-chestDelta, playerDelta);
        return 0;
    }

    private static Map<String, Long> count(Container container) {
        var result = new HashMap<String, Long>();
        for (int slot = 0; slot < container.getContainerSize(); slot++) {
            var stack = container.getItem(slot);
            if (!stack.isEmpty()) result.merge(BuiltInRegistries.ITEM.getKey(stack.getItem()).toString(), (long) stack.getCount(), Long::sum);
        }
        return result;
    }

    private static Optional<Village> village(ModBootstrap bootstrap, ServerLevel level, BlockPos pos) {
        var session = bootstrap.session(level.getServer());
        if (session.isEmpty() || !bootstrap.config().general().enabled()) return Optional.empty();
        return session.get().villages().findContaining(new VillageLocation(level.dimension().identifier().toString(), pos.getX(), pos.getY(), pos.getZ()));
    }

    /** Для сводки: репутация игрока у деревни словами. */
    public static String describe(Entity viewer, VillageId village) {
        if (!(viewer instanceof Player player)) return "";
        int score = get(player, village);
        return score + " — " + Reputation.standing(score).label(PlayerText.russian(player));
    }
}
