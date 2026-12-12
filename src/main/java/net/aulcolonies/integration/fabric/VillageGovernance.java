package net.aulcolonies.integration.fabric;

import net.aulcolonies.citizen.Profession;
import net.aulcolonies.core.ModConstants;
import net.aulcolonies.core.ServerSession;
import net.aulcolonies.economy.NeedPolicy;
import net.aulcolonies.economy.PriorityTable;
import net.aulcolonies.governance.Approval;
import net.aulcolonies.governance.MayorOffice;
import net.aulcolonies.governance.MayorPolicy;
import net.aulcolonies.village.Village;
import net.aulcolonies.village.VillageId;
import net.aulcolonies.village.VillageState;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.level.entity.EntityTypeTest;
import net.minecraft.world.phys.AABB;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Мэр деревни в игре (G1): раз в игровой день для каждого активного поселения с загруженной территорией должность
 * проверяется ({@link MayorOffice}), а мэр решает поправки приоритетов по состоянию поселения ({@link MayorPolicy}).
 * План запросов применяет поправки к приоритетам поселения ({@link #apply}); приоритеты игрока при этом не меняются.
 *
 * <p>Должность хранится тегом {@link #MAYOR_TAG} на самом жителе: тег сохраняется вместе с сущностью, поэтому мэр
 * переживает рестарт без новой схемы сохранения. Умер или ушёл с территории — на следующей проверке должность сразу
 * занимает другой взрослый житель. Если вернувшийся житель тоже несёт тег, остаётся один — с меньшим UUID. Решения дня
 * и их объяснения хранятся только в памяти и показываются командой {@code /aul village mayor}. Срок мэра и выборы (G3) —
 * в {@link VillageElections}: в день выборов должность получает победитель, а при мэре-игроке — NPC-заместитель. Серверный поток.
 */
public final class VillageGovernance {
    public static final String MAYOR_TAG = "aul_colonies.office.mayor";
    public static final long DAY_TICKS = 24_000;
    static final int CHECK_TICKS = 100;

    /**
     * Решение дня: номер игрового дня ({@code gameTime / 24000}), мэр-житель (при мэре-игроке — NPC-заместитель, который
     * решает за него), состояние поселения, поправки с объяснениями и состояние выборов (G3; пусто, пока чанк центра не загружен).
     */
    public record Report(long day, long tick, UUID mayor, MayorPolicy.Input input, MayorPolicy.Decision decision,
                         Optional<VillageElections.Data> term) {}

    private final Map<VillageId, Report> reports = new HashMap<>();
    private long ticks;

    public Optional<Report> report(VillageId village) { return Optional.ofNullable(reports.get(village)); }

    /** Приоритеты поселения с поправками мэра; без решения мэра — как есть. */
    public PriorityTable apply(VillageId village, PriorityTable table) {
        var report = reports.get(village);
        return report == null ? table : MayorPolicy.apply(table, report.decision());
    }

    /** Раз в {@link #CHECK_TICKS} тиков: новое решение, если в поселении наступил новый игровой день. */
    public void tick(MinecraftServer server, ServerSession session, VillageEconomy economy) {
        if (++ticks % CHECK_TICKS != 0) return;
        if (!session.citizens().enabled() || !session.villages().writable()) return;
        for (var village : session.villages().villages()) {
            if (village.state() != VillageState.ACTIVE) {
                reports.remove(village.id());
                continue;
            }
            var level = CitizenController.level(server, village);
            if (level == null || !VillageDevelopment.territoryLoaded(level, village)) continue;
            // G10: присутствие мэра-игрока отмечается при каждой проверке, а не раз в день, — вернувшийся мэр сразу снова мэр.
            VillageElections.presence(level, village);
            var previous = reports.get(village.id());
            if (previous != null && previous.day() == level.getGameTime() / DAY_TICKS) continue;
            try {
                evaluate(level, session, economy, village);
            } catch (RuntimeException e) {
                ModConstants.LOGGER.error("[AUL Colonies] Mayor decision failed for village {}", village.id().value(), e);
            }
        }
    }

    /** Проверка должности и решение мэра сейчас; пусто, если взрослых жителей на территории нет. */
    public Optional<Report> evaluate(ServerLevel level, ServerSession session, VillageEconomy economy, Village village) {
        Objects.requireNonNull(level, "level");
        var all = villagers(level, village);
        var candidates = all.stream().map(villager -> new MayorOffice.Candidate(villager.getUUID(), !villager.isBaby())).toList();
        var tagged = holder(all);
        long today = level.getGameTime() / DAY_TICKS;
        // G12: деление города на участки — только на порогах роста; на управление пока не влияет.
        VillageDistricts.update(level, village, all, today);
        var input = input(level, session, economy, village, all);
        VillageElections.presence(level, village);
        // G3: в день выборов считаются голоса; победитель-житель (или заместитель при мэре-игроке) получает тег должности.
        // G9: в остальные дни — замер одобрения мэра; низкое одобрение три дня подряд назначает досрочные выборы.
        // G10: мэра-игрока нет дольше 3 дней — заместитель с тегом должности действует как и. о. с приоритетами игрока.
        var election = VillageElections.advance(level, village, today, all, tagged, survey(economy, village, all, input));
        var mayor = MayorOffice.appoint(village.id().value(), election.preferred(), candidates);
        VillageElections.acting(level, village, tagged, mayor);
        for (var villager : all) {
            boolean holds = mayor.isPresent() && villager.getUUID().equals(mayor.get());
            if (holds == villager.getTags().contains(MAYOR_TAG)) continue;
            if (holds) villager.addTag(MAYOR_TAG);
            else villager.removeTag(MAYOR_TAG);
            CitizenController.updateDisplay(level, villager);
        }
        if (mayor.isEmpty()) {
            reports.remove(village.id());
            return Optional.empty();
        }
        var decision = MayorPolicy.decide(mayor.get(), input);
        long now = level.getGameTime();
        var report = new Report(now / DAY_TICKS, now, mayor.get(), input, decision,
                VillageElections.read(level, village));
        var previous = reports.put(village.id(), report);
        if (previous == null || !previous.mayor().equals(report.mayor()) || !previous.decision().equals(decision)) {
            ModConstants.LOGGER.info("[AUL Colonies] Village {} mayor {} ({}): {} — {}", village.id().value(), mayor.get(),
                    decision.character(), decision.adjustments(), String.join("; ", decision.reasons()));
        }
        return Optional.of(report);
    }

    /** Состояние поселения для решения мэра: жители с детьми, свободные кровати, еда и брёвна против норм, стройка, ожидание игрока. */
    private static MayorPolicy.Input input(ServerLevel level, ServerSession session, VillageEconomy economy, Village village, List<Villager> all) {
        int residents = all.size();
        int beds = VillageDevelopment.beds(level, village);
        var stock = VillageEconomy.stockById(WarehouseStock.read(level, village, session.warehouses()));
        long food = 0;
        long logs = 0;
        for (var entry : stock.entrySet()) {
            if (NeedPolicy.FOOD_ITEMS.matches(entry.getKey(), VillageEconomy.CATALOG)) food += entry.getValue();
            if (NeedPolicy.WOOD_ITEMS.matches(entry.getKey(), VillageEconomy.CATALOG)) logs += entry.getValue();
        }
        long foodNorm = residents * NeedPolicy.FOOD_PER_CITIZEN;
        long logNorm = NeedPolicy.WOOD_BASE + residents * NeedPolicy.WOOD_PER_CITIZEN;
        var site = session.citizens().constructions().status(level, village.id()).filter(status ->
                status.state() == ConstructionSites.State.ACTIVE || status.state() == ConstructionSites.State.PAUSED);
        var plan = economy.requests().plan(village.id());
        boolean shortOfWood = site.isPresent() && plan.map(snapshot -> snapshot.plan().orders().stream().anyMatch(order ->
                order.profession() == Profession.LUMBERJACK && order.reason().contains("task:build:"))).orElse(false);
        int waitedDays = 0;
        if (plan.isPresent()) {
            var waiting = economy.requests().waiting(village.id());
            long now = level.getGameTime();
            for (var resolution : plan.get().plan().requests()) {
                if (resolution.player() <= 0) continue;
                var since = waiting.get(resolution.request().id());
                if (since != null) waitedDays = (int) Math.max(waitedDays, Math.min(Integer.MAX_VALUE, (now - since) / DAY_TICKS));
            }
        }
        return new MayorPolicy.Input(residents, Math.max(0, beds - residents), food, foodNorm, logs, logNorm, site.isPresent(), shortOfWood,
                waitedDays);
    }

    /**
     * Показатели одобрения мэра (G9): взрослые жители и сколько из них со своей кроватью (память {@code HOME}), еда склада не
     * ниже нормы, очередь заказов плана в норме ({@link Approval#queueInNorm}).
     */
    private static Approval.Survey survey(VillageEconomy economy, Village village, List<Villager> all, MayorPolicy.Input input) {
        int adults = 0;
        int housed = 0;
        for (var villager : all) {
            if (villager.isBaby()) continue;
            adults++;
            if (villager.getBrain().hasMemoryValue(MemoryModuleType.HOME)) housed++;
        }
        int orders = economy.requests().plan(village.id()).map(snapshot -> snapshot.plan().orders().size()).orElse(0);
        return new Approval.Survey(adults, housed, input.food() >= input.foodNorm(),
                Approval.queueInNorm(orders, adults, input.oldestPlayerRequestDays()));
    }

    /** Житель с тегом должности (при нескольких — с меньшим UUID). */
    static Optional<UUID> holder(List<Villager> all) {
        return all.stream().filter(villager -> villager.getTags().contains(MAYOR_TAG)).map(Entity::getUUID).sorted().findFirst();
    }

    /** Живые жители на территории вместе с детьми, по UUID. */
    static List<Villager> villagers(ServerLevel level, Village village) {
        var center = village.center();
        int radius = village.radius();
        return level.getEntities(EntityTypeTest.forClass(Villager.class),
                        new AABB(center.x() - radius, center.y() - 24, center.z() - radius, center.x() + radius + 1, center.y() + 24, center.z() + radius + 1),
                        villager -> villager.isAlive() && CitizenController.inside(village, villager.getBlockX(), villager.getBlockZ()))
                .stream().sorted(java.util.Comparator.comparing(Entity::getUUID)).toList();
    }
}
