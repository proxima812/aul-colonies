package net.aulcolonies.integration.fabric;

import net.aulcolonies.core.ModBootstrap;
import net.aulcolonies.core.ModConstants;
import net.aulcolonies.village.AssemblySchedule;
import net.aulcolonies.village.Village;
import net.aulcolonies.village.VillageId;
import net.aulcolonies.village.VillageState;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.ChatFormatting;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.npc.villager.Villager;

import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Сход жителей (B5): раз в игровой день, в окно {@link AssemblySchedule}, взрослые жители деревни идут к ратуше (место
 * сбора перед кафедрой, мэр — к кафедре), а без ратуши — к колоколу у центра ({@link TownHall#residence}), стоят там до
 * конца окна и возвращаются к делам. Работа жителя на сходе не тикает, а стоит с тем же шагом
 * ({@link CitizenController#assemble}); жителя со срочным шагом ({@link CitizenJob#urgent}) сход не зовёт, пока шаг не
 * закончится. Игроки на территории получают сообщение о начале, а через {@link #ANNOUNCE_DELAY} тиков — объявление мэра:
 * главный пункт плана развития (тот же источник, что {@code /aul village plan}).
 * <p>
 * Сход не начинается и прерывается ночью (вне окна), при рейде у центра, в выгруженной деревне и в неактивной. Состояние
 * сходов — только память сессии: расписание выводится из UUID деревни и номера дня, поэтому после рестарта посреди окна
 * сход продолжается (и сообщение о нём приходит ещё раз). Серверный поток.
 */
public final class VillageAssembly {
    /** Как часто проверяется расписание и подзываются жители. */
    static final int CHECK_TICKS = 20;
    /** Через столько тиков после начала мэр объявляет главный пункт плана — жители успевают дойти. */
    static final int ANNOUNCE_DELAY = 200;
    /** Насколько близко к месту сбора житель считается пришедшим. */
    private static final int GATHER_RADIUS = 3;

    /** Идущий сход деревни: расписание, место, кафедра (у колокола — тот же колокол) и кто на нём. */
    private static final class Meeting {
        final AssemblySchedule schedule;
        final ServerLevel level;
        final BlockPos place;
        final BlockPos podium;
        final boolean hall;
        final Set<UUID> attendees = new HashSet<>();
        boolean announced;

        Meeting(AssemblySchedule schedule, ServerLevel level, BlockPos place, BlockPos podium, boolean hall) {
            this.schedule = schedule;
            this.level = level;
            this.place = place;
            this.podium = podium;
            this.hall = hall;
        }
    }

    private final ModBootstrap bootstrap;
    private final Map<VillageId, Meeting> meetings = new HashMap<>();
    private int ticks;

    private VillageAssembly(ModBootstrap bootstrap) { this.bootstrap = bootstrap; }

    public static void register(ModBootstrap bootstrap) {
        var instances = new IdentityHashMap<MinecraftServer, VillageAssembly>();
        ServerLifecycleEvents.SERVER_STARTED.register(server -> instances.put(server, new VillageAssembly(bootstrap)));
        ServerLifecycleEvents.SERVER_STOPPED.register(instances::remove);
        ServerTickEvents.END_SERVER_TICK.register(server -> {
            var instance = instances.get(server);
            if (instance != null) instance.tick(server);
        });
    }

    void tick(MinecraftServer server) {
        if (++ticks % CHECK_TICKS != 0) return;
        var session = bootstrap.session(server);
        if (session.isEmpty()) return;
        var citizens = session.get().citizens();
        // Выключенные жители: ни одна работа не должна остаться на паузе.
        if (!bootstrap.config().general().enabled() || !citizens.enabled()) {
            for (var id : Set.copyOf(meetings.keySet())) end(citizens, id);
            return;
        }
        var seen = new HashSet<VillageId>();
        for (var village : session.get().villages().villages()) {
            seen.add(village.id());
            update(server, citizens, village);
        }
        for (var id : Set.copyOf(meetings.keySet())) if (!seen.contains(id)) end(citizens, id);
    }

    private void update(MinecraftServer server, CitizenController citizens, Village village) {
        var id = village.id();
        var meeting = meetings.get(id);
        var level = village.state() == VillageState.ACTIVE ? CitizenController.level(server, village) : null;
        if (level == null || !CitizenController.centerLoaded(level, village)) { end(citizens, id); return; }
        long time = level.getDayTime();
        var schedule = AssemblySchedule.at(id, time);
        var center = new BlockPos(village.center().x(), village.center().y(), village.center().z());
        boolean due = schedule.active(time) && !level.isRaided(center);
        if (meeting != null && (!due || !meeting.schedule.equals(schedule) || meeting.level != level)) {
            end(citizens, id);
            meeting = null;
        }
        if (!due) return;
        if (meeting == null) {
            meeting = start(level, village, schedule);
            if (meeting == null) return;
            meetings.put(id, meeting);
            ModConstants.LOGGER.info("[AUL Colonies] Village {}: assembly {} at {} until day time {}", id.value(),
                    meeting.hall ? "in town hall" : "at bell", meeting.place.toShortString(), schedule.end());
            var hall = meeting.hall;
            tell(level, village, player -> PlayerText.t(player, "Сход жителей " + PlayerText.village(player, id)
                    + (hall ? ": все идут в ратушу." : ": все идут к колоколу."), "Village assembly in " + PlayerText.village(player, id)
                    + (hall ? ": everyone heads to the town hall." : ": everyone heads to the bell.")));
        }
        gather(citizens, level, village, meeting);
        if (!meeting.announced && time >= schedule.start() + ANNOUNCE_DELAY) {
            meeting.announced = true;
            announce(server, level, village);
        }
    }

    /** Место схода: ратуша (место сбора и кафедра), без неё — колокол у центра; {@code null} — места нет. */
    private static Meeting start(ServerLevel level, Village village, AssemblySchedule schedule) {
        var hall = TownHall.find(level, village);
        if (hall.isPresent()) return new Meeting(schedule, level, hall.get().gathering(), hall.get().lectern(), true);
        return BellPost.find(level, village).map(bell -> new Meeting(schedule, level, bell, bell, false)).orElse(null);
    }

    /**
     * Зовёт взрослых жителей деревни на территории: не спящих, не торгующих с игроком, не переселенцев и без срочного шага
     * работы. Цель ходьбы обновляется на каждой проверке: дошедшему ванильный мозг снимает её и мог бы увести жителя гулять.
     */
    private static void gather(CitizenController citizens, ServerLevel level, Village village, Meeting meeting) {
        for (var villager : CitizenController.residents(level, village)) {
            var id = villager.getUUID();
            if (!meeting.attendees.contains(id) && (villager.isSleeping() || villager.isTrading()
                    || VillageMigration.migrating(villager) || citizens.urgent(id))) continue;
            if (meeting.attendees.add(id)) citizens.assemble(id);
            if (villager.isSleeping() || villager.isTrading()) continue;
            boolean mayor = villager.getTags().contains(VillageGovernance.MAYOR_TAG);
            var target = mayor ? meeting.podium : meeting.place;
            int radius = mayor ? 1 : GATHER_RADIUS;
            if (CitizenJob.close(villager, target, radius + 0.5)) CitizenJob.look(villager, mayor ? meeting.place : meeting.podium);
            else CitizenJob.walk(villager, target, radius);
        }
    }

    /** Сход окончен: работа участников продолжается, цель ходьбы к месту сбора снимается. */
    private void end(CitizenController citizens, VillageId id) {
        var meeting = meetings.remove(id);
        if (meeting == null) return;
        for (var attendee : meeting.attendees) {
            citizens.dismiss(attendee);
            if (meeting.level.getEntity(attendee) instanceof Villager villager) {
                villager.getBrain().eraseMemory(MemoryModuleType.WALK_TARGET);
                villager.getBrain().eraseMemory(MemoryModuleType.LOOK_TARGET);
            }
        }
        ModConstants.LOGGER.info("[AUL Colonies] Village {}: assembly ended ({} attended)", id.value(), meeting.attendees.size());
    }

    /** Объявление мэра: главный пункт последнего плана развития. */
    private void announce(MinecraftServer server, ServerLevel level, Village village) {
        var plan = bootstrap.development(server).flatMap(development -> development.plan(village.id()));
        var mayor = mayor(server, level, village);
        tell(level, village, player -> {
            String who = mayor.map(name -> PlayerText.t(player, "Мэр " + PlayerText.citizen(player, name), "Mayor " + PlayerText.citizen(player, name)))
                    .orElse(PlayerText.t(player, "Сход", "The assembly"));
            return who + PlayerText.t(player, " объявляет: ", " announces: ") + headline(plan, PlayerText.russian(player));
        });
    }

    /** Имя мэра: игрок-мэр, иначе житель-мэр (NPC) из решения дня. */
    private Optional<String> mayor(MinecraftServer server, ServerLevel level, Village village) {
        var player = VillageElections.current(server, village).flatMap(VillageElections.Data::mayor).map(value -> value.name());
        if (player.isPresent()) return player;
        return bootstrap.economy(server).flatMap(economy -> economy.governance().report(village.id()))
                .map(report -> VillageBoard.citizenName(level, report.mayor()));
    }

    /**
     * Главный пункт плана: решение по жилью и пояснение плана развития, как первая строка {@code /aul village plan}.
     * Пояснение пишется только по-русски (как вывод команд), поэтому нерусскому клиенту — только решение.
     */
    static String headline(Optional<VillageDevelopment.Plan> plan, boolean ru) {
        if (plan.isEmpty()) return ru ? "план деревни ещё не составлен" : "the village plan is not ready yet";
        var last = plan.get();
        String decision = switch (last.decision()) {
            case BUILD -> ru ? "строим новый дом" : "we build a new house";
            case SITE_OPEN -> ru ? "достраиваем начатое" : "we finish the open construction";
            case NO_BUILDER -> ru ? "нужен строитель" : "we need a builder";
            case UNLOADED -> ru ? "ждём, пока загрузится территория" : "waiting for the territory to load";
            case ENOUGH_BEDS -> ru ? "кроватей хватает" : "there are enough beds";
        };
        return ru && !last.detail().isEmpty() ? decision + " — " + last.detail() : decision;
    }

    private static void tell(ServerLevel level, Village village, java.util.function.Function<ServerPlayer, String> text) {
        for (var player : level.players()) {
            if (player.isSpectator() || !CitizenController.inside(village, player.getBlockX(), player.getBlockZ())) continue;
            player.sendSystemMessage(Component.literal(text.apply(player)).withStyle(ChatFormatting.GOLD));
        }
    }

    /** Сход деревни сегодня: окно по времени суток измерения центра; пусто, если измерение не найдено. */
    public static Optional<AssemblySchedule> today(MinecraftServer server, Village village) {
        var level = CitizenController.level(server, village);
        return level == null ? Optional.empty() : Optional.of(AssemblySchedule.at(village.id(), level.getDayTime()));
    }
}
