package net.aulcolonies.integration.fabric;

import com.mojang.brigadier.Command;
import net.aulcolonies.AulColoniesMod;
import net.aulcolonies.citizen.CitizenRoles;
import net.aulcolonies.core.ModBootstrap;
import net.aulcolonies.core.ModConstants;
import net.aulcolonies.core.ServerSession;
import net.aulcolonies.governance.Diplomacy;
import net.aulcolonies.governance.Faction;
import net.aulcolonies.governance.OfficePowers;
import net.aulcolonies.governance.Relation;
import net.aulcolonies.governance.State;
import net.aulcolonies.governance.States;
import net.aulcolonies.village.Village;
import net.aulcolonies.village.VillageId;
import net.aulcolonies.village.VillageLocation;
import net.aulcolonies.village.VillageState;
import net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.minecraft.ChatFormatting;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.animal.golem.IronGolem;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.entity.npc.villager.Villager;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;

/**
 * Дипломатия между фракциями в игре (G17, модуль G7). Отношения ({@link Relation}) лежат в том же вложении мира
 * {@code aul_colonies:states}, что государства и фракции ({@link VillageStates}), по паре ключей {@link States#factionId}.
 *
 * <p><b>События</b> меняют оценку пары ({@link Diplomacy#record}): сделка торговца между поселениями фракций (P9), подарок и
 * кража игрока-члена другой фракции (P6), удар и убийство жителя или голема таким игроком, помощь при рейде (игрок-член или
 * боец другой фракции убил врага на территории под рейдом), нарушение границ (игрок-член вошёл на территорию фракции, с
 * которой у его фракции напряжённость или вражда). Фракция игрока — фракция деревни, в которой он состоит (G11).
 *
 * <p><b>Решение</b> NPC-глав — раз в день при проверке мэра ({@link #daily}, правило {@link Diplomacy#rule}); глава-игрок —
 * командами {@code /aul faction ally|peace|hostile <деревня>}. <b>Влияние</b>: цены и запрет сделок торговца
 * ({@link VillageTrade}), запрет переселения при вражде ({@link VillageMigration}), помощь бойцов союзникам при рейде
 * ({@link #aid}, {@link CombatWork}). Серверный поток.
 */
public final class VillageDiplomacy {
    /** Бойцы идут на помощь союзнику при рейде, если его центр не дальше стольких блоков. */
    public static final int AID_REACH = State.REACH;
    private static final int ANNOUNCE_RADIUS = 256;

    /**
     * Нарушение границ засчитывается игроку у деревни не чаще раза в игровой день. Записи прошлых дней удаляются при новой
     * записи, записи игрока — при его отключении, всё — при остановке сервера.
     */
    private record Crossing(UUID player, VillageId village) {}

    private static final Map<Crossing, Long> CROSSED = new HashMap<>();

    /** Итог события: новое отношение и на сколько изменилась оценка. */
    record Change(Relation relation, int applied) {}

    private VillageDiplomacy() {}

    public static void register(ModBootstrap bootstrap) {
        ServerLivingEntityEvents.AFTER_DEATH.register((entity, source) -> {
            if (entity.level() instanceof ServerLevel level) killed(bootstrap, level, entity, source.getEntity());
        });
        ServerLifecycleEvents.SERVER_STOPPED.register(server -> CROSSED.clear());
        ServerPlayConnectionEvents.DISCONNECT.register((handler, server) -> {
            var id = handler.getPlayer().getUUID();
            CROSSED.keySet().removeIf(key -> key.player().equals(id));
        });
    }

    private static long today(MinecraftServer server) {
        return server.overworld().getGameTime() / VillageGovernance.DAY_TICKS;
    }

    // ---- Чтение ----

    /** Статус между поселениями: союз внутри одной фракции, без записи — мир. */
    public static Relation.Status status(MinecraftServer server, VillageId a, VillageId b) {
        return VillageStates.read(server).status(a.value(), b.value());
    }

    /** Поселение, по которому фракция называется и находится: столица государства или само одиночное поселение. */
    private static UUID village(States registry, UUID faction) {
        return registry.byId(faction).map(State::capital).orElse(faction);
    }

    /** Глава фракции — NPC: раис-житель (или раиса нет) у государства, мэр не игрок у одиночной деревни. */
    private static boolean npc(MinecraftServer server, ServerSession session, States registry, UUID faction) {
        var state = registry.byId(faction);
        if (state.isPresent()) return state.get().rais().filter(State.Rais::player).isEmpty();
        return session.villages().find(new VillageId(faction)).map(found -> VillageStates.head(server, registry, found).isEmpty()).orElse(true);
    }

    /** Деревня, в которой состоит игрок (G11), если она активна. */
    private static Optional<UUID> home(ServerSession session, ServerPlayer player) {
        var id = player.getAttached(VillageMembers.PLAYER);
        if (id == null) return Optional.empty();
        return session.villages().find(new VillageId(id)).filter(found -> found.state() == VillageState.ACTIVE).map(found -> found.id().value());
    }

    // ---- События ----

    /** Событие между поселениями разных фракций; поселения одной фракции — без изменений. */
    static Optional<Change> record(MinecraftServer server, UUID villageA, UUID villageB, Relation.Cause cause, int delta) {
        var before = VillageStates.read(server);
        var a = before.factionId(villageA);
        var b = before.factionId(villageB);
        if (a.equals(b) || delta == 0) return Optional.empty();
        long today = today(server);
        var current = Diplomacy.settle(before.relation(a, b).orElseGet(() -> Relation.of(a, b, today)), today);
        var next = Diplomacy.record(current, cause, delta, today);
        int applied = next.score() - current.score();
        if (next.events().equals(current.events()) && applied == 0) return Optional.empty();
        var after = before.with(next, today);
        if (after == before) return Optional.empty();
        VillageStates.write(server, before, after);
        ModConstants.LOGGER.info("[AUL Colonies] Relation {} - {}: {} {} -> score {} ({})", a, b, cause, applied, next.score(), next.status());
        return Optional.of(new Change(next, applied));
    }

    /** Торговец доставил товар покупателю другой фракции (P9). */
    static void traded(MinecraftServer server, VillageId seller, VillageId buyer) {
        record(server, seller.value(), buyer.value(), Relation.Cause.TRADE, Diplomacy.TRADE);
    }

    /**
     * Поступок игрока-члена одной фракции у деревни другой: подарок, кража, нападение, помощь при рейде. Игроку — строка в чат
     * с причиной и новой оценкой.
     */
    static void playerDeed(ServerPlayer player, Village village, Relation.Cause cause, int delta) {
        var server = player.level().getServer();
        var session = AulColoniesMod.bootstrap().session(server);
        if (session.isEmpty()) return;
        var home = home(session.get(), player);
        if (home.isEmpty()) return;
        record(server, home.get(), village.id().value(), cause, delta).ifPresent(change -> {
            var registry = VillageStates.read(server);
            player.sendSystemMessage(Component.literal(PlayerText.t(player, "Отношения фракций ", "Relations of factions ")).withStyle(ChatFormatting.GRAY)
                    .append(VillageFactions.title(player, registry, home.get()))
                    .append(Component.literal(PlayerText.t(player, " и ", " and ")).withStyle(ChatFormatting.GRAY))
                    .append(VillageFactions.title(player, registry, village.id().value()))
                    .append(Component.literal(": " + (change.applied() > 0 ? "+" : "") + change.applied() + " (" + cause(player, cause) + ")"
                            + PlayerText.t(player, " — оценка ", " — score ") + change.relation().score() + ", " + label(player, change.relation().status()))
                            .withStyle(change.applied() > 0 ? ChatFormatting.GREEN : ChatFormatting.RED)));
        });
    }

    /** Подарок или кража со склада (P6): оценка — половина изменения репутации, не меньше одного очка. */
    static void stash(ServerPlayer player, Village village, int reputation) {
        if (reputation == 0) return;
        int delta = reputation > 0 ? Math.max(1, reputation / 2) : Math.min(-1, reputation / 2);
        playerDeed(player, village, reputation > 0 ? Relation.Cause.GIFT : Relation.Cause.THEFT, delta);
    }

    /** Игрок вошёл на территорию деревни: член фракции при напряжённости или вражде нарушает границу (раз в день). */
    static void entered(ServerPlayer player, ServerSession session, VillageId village) {
        var home = home(session, player);
        if (home.isEmpty()) return;
        var server = player.level().getServer();
        var status = VillageStates.read(server).status(home.get(), village.value());
        if (status != Relation.Status.TENSION && status != Relation.Status.HOSTILITY) return;
        long today = today(server);
        var key = new Crossing(player.getUUID(), village);
        var last = CROSSED.get(key);
        if (last != null && last == today) return;
        CROSSED.values().removeIf(day -> day != today);
        CROSSED.put(key, today);
        var found = session.villages().find(village);
        if (found.isEmpty()) return;
        player.sendSystemMessage(Component.literal(PlayerText.t(player,
                "Вы на земле фракции, с которой у вашей фракции " + label(player, status) + ": это нарушение границ.",
                "You are on the land of a faction your faction is in " + label(player, status) + " with: this is a border violation."))
                .withStyle(ChatFormatting.RED));
        playerDeed(player, found.get(), Relation.Cause.BORDER, Diplomacy.BORDER);
    }

    /** Смерть на территории: убийство жителя или голема игроком другой фракции; враг, убитый при рейде чужим игроком или бойцом. */
    private static void killed(ModBootstrap bootstrap, ServerLevel level, LivingEntity entity, Entity killer) {
        if (killer == null) return;
        var session = bootstrap.session(level.getServer());
        if (session.isEmpty() || !bootstrap.config().general().enabled()) return;
        var village = session.get().villages().findContaining(new VillageLocation(level.dimension().identifier().toString(),
                entity.getBlockX(), entity.getBlockY(), entity.getBlockZ())).filter(found -> found.state() == VillageState.ACTIVE);
        if (village.isEmpty()) return;
        if (entity instanceof Villager && killer instanceof ServerPlayer player) {
            playerDeed(player, village.get(), Relation.Cause.AGGRESSION, Diplomacy.KILL_VILLAGER);
        } else if (entity instanceof IronGolem && killer instanceof ServerPlayer player) {
            playerDeed(player, village.get(), Relation.Cause.AGGRESSION, Diplomacy.KILL_GOLEM);
        } else if (entity instanceof Enemy && raided(level, village.get())) {
            if (killer instanceof ServerPlayer player) {
                playerDeed(player, village.get(), Relation.Cause.RAID_AID, Diplomacy.RAID_AID);
            } else if (killer instanceof Villager fighter) {
                CitizenRoles.home(fighter).ifPresent(home -> record(level.getServer(), home.value(), village.get().id().value(),
                        Relation.Cause.RAID_AID, Diplomacy.RAID_AID));
            }
        }
    }

    private static boolean raided(ServerLevel level, Village village) {
        var center = village.center();
        return level.isRaided(new BlockPos(center.x(), center.y(), center.z()));
    }

    // ---- Помощь союзникам при рейде ----

    /**
     * Куда идти бойцу на помощь (G17): ближайшее поселение-союзник (своё государство или фракция в союзе) под рейдом, в том
     * же измерении, центр не дальше {@link #AID_REACH} блоков. Помогает половина бойцов — по чётности UUID; поселение, у
     * которого рейд у самого, никого не отпускает.
     */
    static Optional<Village> aid(ServerLevel level, Village home, Villager villager) {
        if ((villager.getUUID().getLeastSignificantBits() & 1L) != 0 || raided(level, home)) return Optional.empty();
        var session = AulColoniesMod.bootstrap().session(level.getServer());
        if (session.isEmpty()) return Optional.empty();
        var registry = VillageStates.read(level.getServer());
        Village best = null;
        long bestDistance = Long.MAX_VALUE;
        long reach = (long) AID_REACH * AID_REACH;
        for (var other : session.get().villages().villages()) {
            if (other.id().equals(home.id()) || other.state() != VillageState.ACTIVE
                    || !other.center().dimension().equals(home.center().dimension())) continue;
            long dx = (long) other.center().x() - home.center().x(), dz = (long) other.center().z() - home.center().z();
            long distance = dx * dx + dz * dz;
            if (distance > reach || distance >= bestDistance) continue;
            if (!Diplomacy.aids(registry.status(home.id().value(), other.id().value())) || !raided(level, other)) continue;
            best = other;
            bestDistance = distance;
        }
        return Optional.ofNullable(best);
    }

    // ---- Ежедневное решение ----

    /**
     * Решение NPC-глав по отношениям фракции поселения на сегодня ({@link Diplomacy#rule}); смена статуса — сообщение
     * игрокам рядом с поселениями обеих фракций и запись в журнал. Пары без значения снимаются.
     */
    static void daily(ServerLevel level, ServerSession session, Village village, long today) {
        var server = level.getServer();
        var before = VillageStates.read(server);
        var faction = before.factionId(village.id().value());
        var after = before;
        for (var relation : before.relationsOf(faction)) {
            var settled = Diplomacy.settle(relation, today);
            var next = Diplomacy.rule(settled, npc(server, session, before, settled.first()), npc(server, session, before, settled.second()));
            if (next != settled.status()) {
                var previous = settled.status();
                settled = settled.withStatus(next, today, Relation.Actor.RULE);
                ModConstants.LOGGER.info("[AUL Colonies] Relation {} - {}: {} -> {} by rule (score {})", settled.first(), settled.second(),
                        previous, next, settled.score());
                var changed = settled;
                var registry = after;
                announce(server, session, registry, changed, player -> changeLine(player, registry, changed, previous, Relation.Actor.RULE));
            }
            after = after.with(settled, today);
        }
        VillageStates.write(server, before, after);
    }

    // ---- Текст ----

    static String label(Entity viewer, Relation.Status status) {
        return switch (status) {
            case ALLIANCE -> PlayerText.t(viewer, "союз", "alliance");
            case PEACE -> PlayerText.t(viewer, "мир", "peace");
            case TENSION -> PlayerText.t(viewer, "напряжённость", "tension");
            case HOSTILITY -> PlayerText.t(viewer, "вражда", "hostility");
        };
    }

    private static ChatFormatting color(Relation.Status status) {
        return switch (status) {
            case ALLIANCE -> ChatFormatting.GREEN;
            case PEACE -> ChatFormatting.WHITE;
            case TENSION -> ChatFormatting.GOLD;
            case HOSTILITY -> ChatFormatting.RED;
        };
    }

    private static String cause(Entity viewer, Relation.Cause cause) {
        return switch (cause) {
            case TRADE -> PlayerText.t(viewer, "торговля", "trade");
            case GIFT -> PlayerText.t(viewer, "подарок", "gift");
            case THEFT -> PlayerText.t(viewer, "кража", "theft");
            case RAID_AID -> PlayerText.t(viewer, "помощь при рейде", "raid aid");
            case AGGRESSION -> PlayerText.t(viewer, "нападение на жителей", "attack on residents");
            case BORDER -> PlayerText.t(viewer, "нарушение границ", "border violation");
            case DECLARED -> PlayerText.t(viewer, "объявление вражды", "declared hostility");
        };
    }

    /** Что статус меняет в игре. */
    private static String effect(Entity viewer, Relation.Status status) {
        return switch (status) {
            case ALLIANCE -> PlayerText.t(viewer, "торговцы на четверть дешевле, бойцы помогают при рейде",
                    "merchants a quarter cheaper, fighters help in raids");
            case PEACE -> PlayerText.t(viewer, "обычные торговля и переселение", "normal trade and migration");
            case TENSION -> PlayerText.t(viewer, "торговцы в полтора раза дороже", "merchants one and a half times dearer");
            case HOSTILITY -> PlayerText.t(viewer, "ни торговли, ни переселения", "no trade and no migration");
        };
    }

    /** Почему статус такой и что его изменит — по порогам {@link Diplomacy}. */
    private static String explain(Entity viewer, Relation relation, boolean firstNpc, boolean secondNpc) {
        boolean anyNpc = firstNpc || secondNpc;
        boolean bothNpc = firstNpc && secondNpc;
        return switch (relation.status()) {
            case ALLIANCE -> anyNpc
                    ? PlayerText.t(viewer, "NPC-глава разорвёт союз при оценке ниже " + Diplomacy.BREAK_SCORE,
                    "an NPC head breaks the alliance below score " + Diplomacy.BREAK_SCORE)
                    : PlayerText.t(viewer, "союз глав-игроков; разорвать — /aul faction peace", "an alliance of player heads; break it with /aul faction peace");
            case PEACE, TENSION -> (bothNpc
                    ? PlayerText.t(viewer, "NPC-главы заключат союз с оценки " + Diplomacy.ALLY_SCORE,
                    "NPC heads ally from score " + Diplomacy.ALLY_SCORE)
                    : PlayerText.t(viewer, "союз — /aul faction ally (NPC-глава согласится с оценки " + Diplomacy.ALLY_ACCEPT + ")",
                    "alliance: /aul faction ally (an NPC head agrees from score " + Diplomacy.ALLY_ACCEPT + ")"))
                    + (anyNpc ? PlayerText.t(viewer, "; NPC-глава объявит вражду при " + Diplomacy.HOSTILE_SCORE,
                    "; an NPC head declares hostility at " + Diplomacy.HOSTILE_SCORE) : "")
                    + PlayerText.t(viewer, "; напряжённость — при оценке до " + Diplomacy.TENSION_SCORE + ", проходит выше " + Diplomacy.CALM_SCORE,
                    "; tension at score " + Diplomacy.TENSION_SCORE + " or lower, gone above " + Diplomacy.CALM_SCORE);
            case HOSTILITY -> bothNpc
                    ? PlayerText.t(viewer, "NPC-главы помирятся с оценки " + Diplomacy.PEACE_SCORE, "NPC heads make peace from score " + Diplomacy.PEACE_SCORE)
                    : PlayerText.t(viewer, "мир — /aul faction peace (NPC-глава согласится с оценки " + Diplomacy.PEACE_ACCEPT + ")",
                    "peace: /aul faction peace (an NPC head agrees from score " + Diplomacy.PEACE_ACCEPT + ")");
        };
    }

    private static String actor(Entity viewer, Relation.Actor actor) {
        return switch (actor) {
            case RULE -> PlayerText.t(viewer, "по правилу NPC-глав", "by the NPC heads' rule");
            case PLAYER -> PlayerText.t(viewer, "решением главы-игрока", "by a player head");
            case OPERATOR -> PlayerText.t(viewer, "оператором", "by an operator");
        };
    }

    private static MutableComponent pair(Entity viewer, States registry, Relation relation) {
        return Component.empty().append(VillageFactions.title(viewer, registry, village(registry, relation.first())))
                .append(Component.literal(" — ").withStyle(ChatFormatting.GRAY))
                .append(VillageFactions.title(viewer, registry, village(registry, relation.second())));
    }

    private static Component changeLine(Entity viewer, States registry, Relation relation, Relation.Status previous, Relation.Actor by) {
        return Component.literal(PlayerText.t(viewer, "Дипломатия: ", "Diplomacy: ")).withStyle(ChatFormatting.AQUA)
                .append(pair(viewer, registry, relation))
                .append(Component.literal(": " + label(viewer, previous) + " → " + label(viewer, relation.status()) + " (" + actor(viewer, by)
                        + PlayerText.t(viewer, ", оценка ", ", score ") + relation.score() + "). " + effect(viewer, relation.status()) + ".")
                        .withStyle(color(relation.status())));
    }

    /** Сообщение игрокам в {@link #ANNOUNCE_RADIUS} блоках от поселений обеих фракций пары, каждому один раз. */
    private static void announce(MinecraftServer server, ServerSession session, States registry, Relation relation,
                                 Function<ServerPlayer, Component> text) {
        var villages = new HashSet<UUID>();
        villages.addAll(registry.side(village(registry, relation.first())));
        villages.addAll(registry.side(village(registry, relation.second())));
        var told = new HashSet<UUID>();
        for (var id : villages) {
            var found = session.villages().find(new VillageId(id));
            if (found.isEmpty()) continue;
            var level = CitizenController.level(server, found.get());
            if (level == null) continue;
            var center = found.get().center();
            for (var player : level.players()) {
                double dx = player.getX() - center.x(), dz = player.getZ() - center.z();
                if (dx * dx + dz * dz > (double) ANNOUNCE_RADIUS * ANNOUNCE_RADIUS || !told.add(player.getUUID())) continue;
                player.sendSystemMessage(text.apply(player));
            }
        }
    }

    /** Строка сводки у колокола: отношения фракции, кроме мира (не больше трёх); без них — пусто. */
    static Optional<Component> summary(ServerPlayer viewer, MinecraftServer server, Village village) {
        var registry = VillageStates.read(server);
        var faction = registry.factionId(village.id().value());
        var shown = registry.relationsOf(faction).stream().filter(relation -> relation.status() != Relation.Status.PEACE).limit(3).toList();
        if (shown.isEmpty()) return Optional.empty();
        var line = Component.literal(PlayerText.t(viewer, "Дипломатия: ", "Diplomacy: ")).withStyle(ChatFormatting.GRAY);
        for (int index = 0; index < shown.size(); index++) {
            var relation = shown.get(index);
            if (index > 0) line.append(Component.literal("; ").withStyle(ChatFormatting.GRAY));
            line.append(Component.literal(label(viewer, relation.status()) + PlayerText.t(viewer, " с ", " with ")).withStyle(color(relation.status())))
                    .append(VillageFactions.title(viewer, registry, village(registry, relation.other(faction))));
        }
        return Optional.of(line.append(Component.literal(PlayerText.t(viewer, " — /aul faction relations", " — /aul faction relations"))
                .withStyle(ChatFormatting.GRAY)));
    }

    /** Добавка к строке при входе на территорию: отношение фракции игрока к фракции деревни, кроме мира. */
    static Optional<Component> greeting(ServerPlayer viewer, ServerSession session, MinecraftServer server, VillageId village) {
        var home = home(session, viewer);
        if (home.isEmpty()) return Optional.empty();
        var registry = VillageStates.read(server);
        if (registry.factionId(home.get()).equals(registry.factionId(village.value()))) return Optional.empty();
        var status = registry.status(home.get(), village.value());
        if (status == Relation.Status.PEACE) return Optional.empty();
        return Optional.of(Component.literal(" · " + label(viewer, status)).withStyle(color(status)));
    }

    // ---- Команды ----

    private record Here(ServerPlayer player, ServerSession session, MinecraftServer server, Village village, long today) {}

    private static Here here(ServerPlayer player, ModBootstrap bootstrap) {
        var server = player.level().getServer();
        var session = bootstrap.session(server);
        if (session.isEmpty() || !bootstrap.config().general().enabled()) {
            tell(player, ChatFormatting.RED, "AUL Colonies: серверная сессия ещё не запущена.", "AUL Colonies: the server session has not started yet.");
            return null;
        }
        var village = session.get().villages().findContaining(new VillageLocation(player.level().dimension().identifier().toString(),
                player.getBlockX(), player.getBlockY(), player.getBlockZ())).filter(found -> found.state() == VillageState.ACTIVE);
        if (village.isEmpty()) {
            tell(player, ChatFormatting.RED, "Встаньте на территорию деревни.", "Stand on a village's territory.");
            return null;
        }
        return new Here(player, session.get(), server, village.get(), today(server));
    }

    private static void tell(ServerPlayer player, ChatFormatting color, String ru, String en) {
        player.sendSystemMessage(Component.literal(PlayerText.t(player, ru, en)).withStyle(color));
    }

    /** {@code /aul faction relations}: отношения фракции деревни, где стоит игрок, с оценкой, событиями и объяснением. */
    public static int relations(ServerPlayer player, ModBootstrap bootstrap) {
        var here = here(player, bootstrap);
        if (here == null) return 0;
        var registry = VillageStates.read(here.server());
        var faction = registry.factionId(here.village().id().value());
        player.sendSystemMessage(Component.literal(PlayerText.t(player, "Отношения фракции ", "Relations of the faction ")).withStyle(ChatFormatting.GOLD)
                .append(VillageFactions.title(player, registry, here.village().id().value())));
        var list = registry.relationsOf(faction);
        if (list.isEmpty()) {
            tell(player, ChatFormatting.GRAY, "Со всеми фракциями мир, оценка 0: событий ещё не было.", "Peace with every faction, score 0: no events yet.");
        }
        for (var stored : list) {
            var relation = Diplomacy.settle(stored, here.today());
            var other = relation.other(faction);
            var line = Component.literal("• ").append(VillageFactions.title(player, registry, village(registry, other)))
                    .append(Component.literal(" — " + label(player, relation.status())).withStyle(color(relation.status())))
                    .append(Component.literal(PlayerText.t(player, ", оценка ", ", score ") + relation.score() + " ("
                            + actor(player, relation.by()) + PlayerText.t(player, ", с дня ", ", since day ") + relation.since() + "); "
                            + effect(player, relation.status()) + "."));
            player.sendSystemMessage(line);
            var why = new StringBuilder();
            for (var event : relation.events().reversed()) {
                if (!why.isEmpty()) why.append(", ");
                why.append(cause(player, event.cause())).append(' ').append(event.delta() > 0 ? "+" : "").append(event.delta())
                        .append(PlayerText.t(player, " (день ", " (day ")).append(event.day()).append(')');
            }
            if (!why.isEmpty()) tell(player, ChatFormatting.GRAY, "  События: " + why, "  Events: " + why);
            relation.offer().ifPresent(offer -> tell(player, ChatFormatting.YELLOW,
                    "  Предложение " + (offer.status() == Relation.Status.ALLIANCE ? "союза" : "мира") + " от "
                            + (offer.from().equals(faction) ? "вашей фракции" : "этой фракции") + " (день " + offer.day() + ")",
                    "  " + (offer.status() == Relation.Status.ALLIANCE ? "Alliance" : "Peace") + " offer from "
                            + (offer.from().equals(faction) ? "your faction" : "this faction") + " (day " + offer.day() + ")"));
            var explanation = explain(player, relation, npc(here.server(), here.session(), registry, relation.first()),
                    npc(here.server(), here.session(), registry, relation.second()));
            tell(player, ChatFormatting.GRAY, "  " + explanation, "  " + explanation);
        }
        tell(player, ChatFormatting.GRAY,
                "Оценка растёт от торговли, подарков и помощи при рейде, падает от краж, нападений и нарушений границ; без событий "
                        + "возвращается к нулю на " + Diplomacy.DECAY_PER_DAY + " в день. NPC-глава решает раз в день; глава-игрок — "
                        + "/aul faction ally|peace|hostile <деревня>.",
                "The score grows with trade, gifts and raid aid and falls with theft, attacks and border violations; without events "
                        + "it returns to zero by " + Diplomacy.DECAY_PER_DAY + " a day. An NPC head decides daily; a player head uses "
                        + "/aul faction ally|peace|hostile <village>.");
        return Command.SINGLE_SUCCESS;
    }

    /** Поселения других фракций в том же измерении не дальше {@link Faction#NEIGHBOUR_DISTANCE} блоков (для выбора и подсказок). */
    private static List<UUID> others(ServerSession session, States registry, Village own) {
        var side = registry.side(own.id().value());
        long reach = (long) Faction.NEIGHBOUR_DISTANCE * Faction.NEIGHBOUR_DISTANCE;
        var result = new ArrayList<UUID>();
        for (var other : session.villages().villages()) {
            if (other.state() != VillageState.ACTIVE || side.contains(other.id().value())
                    || !other.center().dimension().equals(own.center().dimension())) continue;
            long dx = (long) other.center().x() - own.center().x(), dz = (long) other.center().z() - own.center().z();
            if (dx * dx + dz * dz <= reach) result.add(other.id().value());
        }
        return result;
    }

    /** Имена поселений других фракций рядом (для подсказок команды). */
    public static List<String> targets(ServerPlayer player, ModBootstrap bootstrap) {
        var session = bootstrap.session(player.level().getServer());
        if (session.isEmpty()) return List.of();
        var village = session.get().villages().findContaining(new VillageLocation(player.level().dimension().identifier().toString(),
                player.getBlockX(), player.getBlockY(), player.getBlockZ()));
        if (village.isEmpty()) return List.of();
        var registry = VillageStates.read(player.level().getServer());
        return others(session.get(), registry, village.get()).stream().map(id -> VillageStates.name(player, id)).toList();
    }

    /**
     * {@code /aul faction ally|peace|hostile <деревня>}: глава-игрок фракции деревни, где стоит игрок (раис-игрок государства
     * или мэр-игрок одиночной деревни, {@link OfficePowers.Power#DIPLOMACY}), меняет отношение к фракции названного поселения.
     * Вражду и разрыв союза объявляют в одиночку; союз и мир после вражды — по согласию: глава-игрок другой стороны отвечает
     * тем же, NPC-глава соглашается по {@link Diplomacy#accepts}. Оператор, не будучи главой, ставит статус сам.
     */
    public static int declare(ServerPlayer player, ModBootstrap bootstrap, String input, Relation.Status wanted, boolean operator) {
        var here = here(player, bootstrap);
        if (here == null) return 0;
        var server = here.server();
        var before = VillageStates.read(server);
        var own = here.village();
        var state = before.of(own.id().value());
        boolean head = state.isPresent()
                ? state.get().rais().filter(State.Rais::player).map(State.Rais::holder).filter(player.getUUID()::equals).isPresent()
                : player.level() instanceof ServerLevel level
                && OfficePowers.allows(VillageElections.playerMayor(level, own), player.getUUID(), OfficePowers.Power.DIPLOMACY);
        if (!head && !operator) {
            tell(player, ChatFormatting.RED, "Дипломатию ведёт глава фракции: раис-игрок государства или мэр-игрок одиночной деревни. Вы не глава фракции "
                            + PlayerText.village(player, own.id()) + ".",
                    "Diplomacy is run by the faction head: a player rais or the player mayor of a lone village. You do not head the faction of "
                            + PlayerText.village(player, own.id()) + ".");
            return 0;
        }
        var options = others(here.session(), before, own);
        var chosen = input == null ? Optional.<UUID>empty() : VillageStates.match(options, input);
        if (chosen.isEmpty()) {
            var names = options.isEmpty() ? PlayerText.t(player, "нет", "none")
                    : String.join(", ", options.stream().map(id -> VillageStates.name(player, id)).toList());
            tell(player, input == null ? ChatFormatting.GOLD : ChatFormatting.RED,
                    (input == null ? "" : "Не найдено однозначно: «" + input + "». ") + "Поселения других фракций не дальше "
                            + Faction.NEIGHBOUR_DISTANCE + " блоков: " + names + ".",
                    (input == null ? "" : "No unique match for \"" + input + "\". ") + "Settlements of other factions within "
                            + Faction.NEIGHBOUR_DISTANCE + " blocks: " + names + ".");
            return input == null ? Command.SINGLE_SUCCESS : 0;
        }
        var target = here.session().villages().find(new VillageId(chosen.get())).orElseThrow();
        var mine = before.factionId(own.id().value());
        var theirs = before.factionId(target.id().value());
        long today = here.today();
        var relation = Diplomacy.settle(before.relation(mine, theirs).orElseGet(() -> Relation.of(mine, theirs, today)), today);
        var actor = head ? Relation.Actor.PLAYER : Relation.Actor.OPERATOR;
        var current = relation.status();
        switch (wanted) {
            case HOSTILITY -> {
                if (current == Relation.Status.HOSTILITY) return already(player, current);
                var declared = Diplomacy.record(relation, Relation.Cause.DECLARED, Diplomacy.DECLARE, today);
                return apply(here, before, declared.withStatus(Relation.Status.HOSTILITY, today, actor), current, actor);
            }
            case PEACE -> {
                if (current == Relation.Status.PEACE || current == Relation.Status.TENSION) return already(player, current);
                // Союз разрывается в одиночку; мир после вражды — по согласию.
                if (current == Relation.Status.ALLIANCE) return apply(here, before, relation.withStatus(Diplomacy.calm(relation.score()), today, actor), current, actor);
            }
            case ALLIANCE -> {
                if (current == Relation.Status.ALLIANCE) return already(player, current);
                if (current == Relation.Status.HOSTILITY) {
                    tell(player, ChatFormatting.RED, "Сначала мир: /aul faction peace " + VillageStates.name(player, target.id().value()) + ".",
                            "Make peace first: /aul faction peace " + VillageStates.name(player, target.id().value()) + ".");
                    return 0;
                }
            }
            default -> {
                return 0;
            }
        }
        if (!head) return apply(here, before, relation.withStatus(wanted, today, actor), current, actor);
        var otherHead = VillageStates.head(server, before, target);
        if (otherHead.isPresent()) {
            var offer = relation.offer().filter(value -> value.from().equals(theirs) && value.status() == wanted && value.fresh(today));
            if (offer.isPresent()) return apply(here, before, relation.withStatus(wanted, today, actor), current, actor);
            var after = before.with(relation.withOffer(Optional.of(new Relation.Offer(mine, wanted, today))), today);
            VillageStates.write(server, before, after);
            String what = PlayerText.t(player, wanted == Relation.Status.ALLIANCE ? "союза" : "мира", wanted == Relation.Status.ALLIANCE ? "alliance" : "peace");
            tell(player, ChatFormatting.YELLOW, "Предложение " + what + " отправлено главе фракции " + VillageFactions.name(player, before, target.id().value())
                            + ": оно примется, когда глава ответит тем же (в течение " + States.PROPOSAL_DAYS + " дн.).",
                    "The " + what + " offer was sent to the head of " + VillageFactions.name(player, before, target.id().value())
                            + ": it takes effect when they answer in kind (within " + States.PROPOSAL_DAYS + " days).");
            var other = server.getPlayerList().getPlayer(otherHead.get());
            if (other != null) {
                String command = (wanted == Relation.Status.ALLIANCE ? "/aul faction ally " : "/aul faction peace ") + VillageStates.name(other, own.id().value());
                tell(other, ChatFormatting.GOLD, player.getName().getString() + " предлагает " + (wanted == Relation.Status.ALLIANCE ? "союз" : "мир") + " фракции " + VillageFactions.name(other, before, target.id().value()) + ": " + command + " на территории своей деревни.",
                        player.getName().getString() + " offers " + (wanted == Relation.Status.ALLIANCE ? "an alliance" : "peace") + " to "
                                + VillageFactions.name(other, before, target.id().value()) + ": " + command + " on your village's territory.");
            }
            ModConstants.LOGGER.info("[AUL Colonies] Relation offer {} -> {}: {} by {}", mine, theirs, wanted, player.getUUID());
            return Command.SINGLE_SUCCESS;
        }
        if (!Diplomacy.accepts(wanted, relation.score())) {
            int need = wanted == Relation.Status.ALLIANCE ? Diplomacy.ALLY_ACCEPT : Diplomacy.PEACE_ACCEPT;
            tell(player, ChatFormatting.RED, "NPC-глава фракции " + VillageFactions.name(player, before, target.id().value()) + " отказал: оценка отношений "
                            + relation.score() + ", нужно не меньше " + need + ". Торговля, подарки и помощь при рейде поднимают оценку.",
                    "The NPC head of " + VillageFactions.name(player, before, target.id().value()) + " refused: the relation score is " + relation.score()
                            + ", at least " + need + " is needed. Trade, gifts and raid aid raise the score.");
            return 0;
        }
        return apply(here, before, relation.withStatus(wanted, today, actor), current, actor);
    }

    private static int already(ServerPlayer player, Relation.Status status) {
        tell(player, ChatFormatting.YELLOW, "Статус уже такой: " + label(player, status) + ".", "The status is already " + label(player, status) + ".");
        return 0;
    }

    private static int apply(Here here, States before, Relation relation, Relation.Status previous, Relation.Actor actor) {
        var after = before.with(relation, here.today());
        if (after == before && before.relation(relation.first(), relation.second()).isEmpty()) {
            tell(here.player(), ChatFormatting.RED, "Отношений в мире слишком много (" + States.MAX_RELATIONS + "): записать некуда.",
                    "Too many relations in the world (" + States.MAX_RELATIONS + "): nowhere to record.");
            return 0;
        }
        VillageStates.write(here.server(), before, after);
        ModConstants.LOGGER.info("[AUL Colonies] Relation {} - {}: {} -> {} by {} {}", relation.first(), relation.second(), previous,
                relation.status(), actor, here.player().getUUID());
        announce(here.server(), here.session(), after, relation, viewer -> changeLine(viewer, after, relation, previous, actor));
        if (!told(here, after, relation)) here.player().sendSystemMessage(changeLine(here.player(), after, relation, previous, actor));
        return Command.SINGLE_SUCCESS;
    }

    /** Игрок уже получил сообщение рассылкой (стоит в {@link #ANNOUNCE_RADIUS} блоках от поселений пары). */
    private static boolean told(Here here, States registry, Relation relation) {
        var villages = new HashSet<UUID>(registry.side(village(registry, relation.first())));
        villages.addAll(registry.side(village(registry, relation.second())));
        for (var id : villages) {
            var found = here.session().villages().find(new VillageId(id));
            if (found.isEmpty() || !found.get().center().dimension().equals(here.player().level().dimension().identifier().toString())) continue;
            double dx = here.player().getX() - found.get().center().x(), dz = here.player().getZ() - found.get().center().z();
            if (dx * dx + dz * dz <= (double) ANNOUNCE_RADIUS * ANNOUNCE_RADIUS) return true;
        }
        return false;
    }
}
