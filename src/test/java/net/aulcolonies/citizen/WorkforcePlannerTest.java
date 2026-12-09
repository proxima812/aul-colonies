package net.aulcolonies.citizen;

import net.aulcolonies.citizen.WorkforcePlanner.Assignment;
import net.aulcolonies.citizen.WorkforcePlanner.Citizen;
import net.aulcolonies.citizen.WorkforcePlanner.Demand;
import net.aulcolonies.citizen.WorkforcePlanner.Input;
import net.aulcolonies.citizen.WorkforcePlanner.Reason;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;

import static net.aulcolonies.citizen.Profession.*;
import static org.junit.jupiter.api.Assertions.*;

class WorkforcePlannerTest {
    private static final int INTERVAL = WorkforcePlanner.REASSIGN_INTERVAL_TICKS;

    private static UUID id(int n) { return new UUID(0, n); }

    private static Citizen free(int n) { return new Citizen(id(n), UNASSIGNED, false, true); }

    private static Citizen worker(int n, Profession role) { return new Citizen(id(n), role, false, true); }

    /** Спрос волны 3: строитель, лесоруб, фермер — в порядке приоритета. */
    private static List<Demand> demand(int builders, int lumberjacks, int farmers) {
        return List.of(new Demand(BUILDER, builders, 1), new Demand(LUMBERJACK, lumberjacks, lumberjacks),
                new Demand(FARMER, farmers, farmers));
    }

    private static WorkforcePlanner.Result plan(List<Citizen> citizens, List<Demand> demand) {
        return WorkforcePlanner.plan(new Input(citizens, demand, 5000, WorkforcePlanner.NEVER, INTERVAL));
    }

    private static Assignment assign(int n, Profession to) { return new Assignment(id(n), UNASSIGNED, to, Reason.ASSIGN); }

    @Test void freeCitizensFollowPriorityThenUuidAndTheResultDoesNotDependOnInputOrder() {
        var citizens = new ArrayList<>(List.of(free(4), free(2), free(1), free(3)));
        var expected = List.of(assign(1, BUILDER), assign(2, LUMBERJACK), assign(3, FARMER));
        var result = plan(citizens, demand(1, 1, 1));
        assertEquals(expected, result.assignments());
        assertTrue(result.unmet().isEmpty(), "Everything is staffed: " + result.unmet());
        assertFalse(result.reassigned());
        var random = new Random(42);
        for (int round = 0; round < 20; round++) {
            Collections.shuffle(citizens, random);
            assertEquals(expected, plan(citizens, demand(1, 1, 1)).assignments(), "Deterministic for " + citizens);
        }
        // Без нужды в доме строителя нет: житель с меньшим UUID идёт в лесорубы.
        assertEquals(List.of(assign(1, LUMBERJACK), assign(2, FARMER)), plan(citizens, demand(0, 1, 1)).assignments());
    }

    @Test void pinnedRolesAreNeverChangedAndCountTowardDemand() {
        var pinnedBuilder = new Citizen(id(1), BUILDER, true, true);
        var pinnedIdle = new Citizen(id(2), UNASSIGNED, true, true);
        var pinnedFarmer = new Citizen(id(3), FARMER, true, true);
        var result = plan(List.of(pinnedBuilder, pinnedIdle, pinnedFarmer, free(4)), demand(1, 1, 1));
        // Строитель и фермер уже есть (закреплены), закреплённый без роли работы не получает.
        assertEquals(List.of(assign(4, LUMBERJACK)), result.assignments());
        // Закреплённый фермер сверх нулевой квоты не трогается, хотя строителю не хватает рук.
        var lonely = plan(List.of(pinnedFarmer, pinnedIdle), demand(1, 0, 0));
        assertTrue(lonely.assignments().isEmpty(), "Pinned citizens must not move: " + lonely);
        assertEquals(Map.of(BUILDER, 1), lonely.unmet());
    }

    @Test void quotaCapsTheDemand() {
        var citizens = List.of(free(1), free(2), free(3));
        var twoWanted = List.of(new Demand(BUILDER, 3, 1));
        assertEquals(List.of(assign(1, BUILDER)), plan(citizens, twoWanted).assignments(), "Quota 1 allows one builder");
        var none = plan(citizens, List.of(new Demand(BUILDER, 1, 0)));
        assertTrue(none.assignments().isEmpty() && none.unmet().isEmpty(), "Quota 0 disables the profession: " + none);
    }

    @Test void nitwitsNeverReceiveARoleButKeepAnOldOne() {
        var nitwit = new Citizen(id(1), UNASSIGNED, false, false);
        var result = plan(List.of(nitwit, free(2)), demand(1, 1, 0));
        assertEquals(List.of(assign(2, BUILDER)), result.assignments());
        assertEquals(Map.of(LUMBERJACK, 1), result.unmet());
        // Роль из старого мира у негодного к работе жителя остаётся и закрывает квоту.
        var oldLumberjack = new Citizen(id(1), LUMBERJACK, false, false);
        assertEquals(List.of(assign(2, FARMER)), plan(List.of(oldLumberjack, free(2)), demand(0, 1, 1)).assignments());
    }

    @Test void vanillaFarmerGoesToFarmersFirst() {
        var vanilla = new Citizen(id(1), UNASSIGNED, false, true, FARMER);
        // Меньший UUID у ванильного фермера, но строителем становится обычный житель.
        assertEquals(List.of(assign(2, BUILDER), assign(1, FARMER)), plan(List.of(vanilla, free(2)), demand(1, 1, 1)).assignments());
        assertEquals(List.of(assign(2, LUMBERJACK), assign(1, FARMER)), plan(List.of(vanilla, free(2)), demand(0, 1, 1)).assignments());
        // Единственный житель — ванильный фермер: он остаётся фермером, строителю не хватает рук.
        var alone = plan(List.of(vanilla), demand(1, 1, 1));
        assertEquals(List.of(assign(1, FARMER)), alone.assignments());
        assertEquals(Map.of(BUILDER, 1, LUMBERJACK, 1), alone.unmet());
        // Квоты фермеров нет — ванильный фермер работает там, где нужен.
        assertEquals(List.of(assign(1, BUILDER)), plan(List.of(vanilla), demand(1, 1, 0)).assignments());
    }

    @Test void surplusWorkerIsReassignedToAMoreImportantProfession() {
        var lumberjack = worker(1, LUMBERJACK);
        var farmer = worker(2, FARMER);
        // Поселению нужен дом: на двоих доли — строитель и лесоруб, у фермеров избыток.
        var result = plan(List.of(lumberjack, farmer), demand(1, 1, 1));
        assertEquals(List.of(new Assignment(id(2), FARMER, BUILDER, Reason.REASSIGN)), result.assignments());
        assertTrue(result.reassigned());
        assertEquals(Map.of(FARMER, 1), result.unmet());
        // Дом построен: строитель снова нужен фермерам.
        var back = plan(List.of(lumberjack, worker(2, BUILDER)), demand(0, 1, 1));
        assertEquals(List.of(new Assignment(id(2), BUILDER, FARMER, Reason.REASSIGN)), back.assignments());
    }

    @Test void reassignmentIsRateLimitedButFreeCitizensAreNot() {
        var citizens = List.of(worker(1, LUMBERJACK), worker(2, FARMER));
        long now = 10_000;
        var recent = WorkforcePlanner.plan(new Input(citizens, demand(1, 1, 1), now, now - INTERVAL + 1, INTERVAL));
        assertTrue(recent.assignments().isEmpty(), "A reassignment inside the interval must wait: " + recent);
        assertEquals(Map.of(BUILDER, 1), recent.unmet());
        var later = WorkforcePlanner.plan(new Input(citizens, demand(1, 1, 1), now, now - INTERVAL, INTERVAL));
        assertEquals(List.of(new Assignment(id(2), FARMER, BUILDER, Reason.REASSIGN)), later.assignments());
        // Свободный житель назначается сразу, даже внутри интервала.
        var withFree = WorkforcePlanner.plan(new Input(List.of(worker(1, LUMBERJACK), worker(2, FARMER), free(3)),
                demand(1, 1, 1), now, now - 1, INTERVAL));
        assertEquals(List.of(assign(3, BUILDER)), withFree.assignments());
    }

    @Test void atMostOneReassignmentPerPass() {
        var citizens = List.of(worker(1, FARMER), worker(2, FARMER), worker(3, FARMER));
        var first = plan(citizens, demand(1, 1, 1));
        assertEquals(List.of(new Assignment(id(1), FARMER, BUILDER, Reason.REASSIGN)), first.assignments());
        assertEquals(Map.of(LUMBERJACK, 1), first.unmet());
        var second = WorkforcePlanner.plan(new Input(List.of(worker(1, BUILDER), worker(2, FARMER), worker(3, FARMER)),
                demand(1, 1, 1), 5000 + INTERVAL, 5000, INTERVAL));
        assertEquals(List.of(new Assignment(id(2), FARMER, LUMBERJACK, Reason.REASSIGN)), second.assignments());
        assertTrue(second.unmet().isEmpty());
    }

    @Test void workerWithoutDemandKeepsItsRole() {
        // Строитель без стройки и без нужды в доме не становится «без профессии».
        var idleBuilder = plan(List.of(worker(1, BUILDER), worker(2, LUMBERJACK)), demand(0, 1, 0));
        assertTrue(idleBuilder.assignments().isEmpty(), "No demand elsewhere, nothing changes: " + idleBuilder);
        // Двое лесорубов при квоте 1 работают оба, пока их доля не нужна другой профессии.
        var twoLumberjacks = plan(List.of(worker(1, LUMBERJACK), worker(2, LUMBERJACK)), demand(0, 1, 0));
        assertTrue(twoLumberjacks.assignments().isEmpty());
        // Строитель без спроса — резерв: при недоборе лесорубов он переходит к ним.
        var reserve = plan(List.of(worker(1, BUILDER)), demand(0, 1, 0));
        assertEquals(List.of(new Assignment(id(1), BUILDER, LUMBERJACK, Reason.REASSIGN)), reserve.assignments());
    }

    @Test void professionsOutsideTheDemandListAreLeftAlone() {
        // Профессия без строки спроса (например, новая роль до подключения её спроса) не отдаёт и не получает работников.
        var unknown = plan(List.of(worker(1, BUILDER), free(2)), List.of(new Demand(LUMBERJACK, 2, 2)));
        assertEquals(List.of(assign(2, LUMBERJACK)), unknown.assignments());
        assertEquals(Map.of(LUMBERJACK, 1), unknown.unmet());
        var none = plan(List.of(free(1)), List.of());
        assertTrue(none.assignments().isEmpty() && none.unmet().isEmpty(), "Empty demand assigns nothing: " + none);
    }

    @Test void donorIsTheLeastImportantSurplusAndKeepsItsPreferredWorker() {
        var vanilla = new Citizen(id(1), FARMER, false, true, FARMER);
        var plainFarmer = worker(2, FARMER);
        var lumberjack = worker(3, LUMBERJACK);
        var extraLumberjack = worker(4, LUMBERJACK);
        // Доли: строитель 1, лесоруб 1, фермер 1 (ванильный). Избыток у фермеров и лесорубов — берётся у фермеров
        // (наименее важная профессия), и уходит обычный фермер, а не ванильный.
        var result = plan(List.of(vanilla, plainFarmer, lumberjack, extraLumberjack), demand(1, 1, 1));
        assertEquals(List.of(new Assignment(id(2), FARMER, BUILDER, Reason.REASSIGN)), result.assignments());
    }

    @Test void gatherersFollowTheOrderedVolumeOnePerStack() {
        assertEquals(0, WorkforcePlanner.gatherers(0), "No orders, no lumberjack or farmer");
        assertEquals(1, WorkforcePlanner.gatherers(1), "Any order calls one worker");
        assertEquals(1, WorkforcePlanner.gatherers(WorkforcePlanner.ITEMS_PER_GATHERER));
        assertEquals(2, WorkforcePlanner.gatherers(WorkforcePlanner.ITEMS_PER_GATHERER + 1), "A larger volume calls one more");
        assertEquals(3, WorkforcePlanner.gatherers(3 * WorkforcePlanner.ITEMS_PER_GATHERER));
        assertEquals(Integer.MAX_VALUE, WorkforcePlanner.gatherers(Long.MAX_VALUE), "Huge orders saturate instead of overflowing");
        // Верх — квота: огромный объём при квоте 2 даёт двух работников.
        assertEquals(2, new Demand(LUMBERJACK, WorkforcePlanner.gatherers(Long.MAX_VALUE), 2).target());
        assertThrows(IllegalArgumentException.class, () -> WorkforcePlanner.gatherers(-1));
    }

    @Test void quotaGrowsWithAdultsOnePerShare() {
        // Лесорубы: квота конфигурации 4, один на 4 взрослых (docs/GROWTH_PLAN.md, R2).
        assertEquals(1, WorkforcePlanner.quota(4, 4, 4));
        assertEquals(1, WorkforcePlanner.quota(4, 7, 4), "Share rounds down");
        assertEquals(2, WorkforcePlanner.quota(4, 8, 4));
        assertEquals(4, WorkforcePlanner.quota(4, 40, 4), "Configured quota caps a large village");
    }

    @Test void smallVillageKeepsOneWorkerButZeroQuotaDisablesTheProfession() {
        assertEquals(1, WorkforcePlanner.quota(4, 3, 4), "Fewer adults than a share still get one worker, as before R2");
        assertEquals(1, WorkforcePlanner.quota(2, 0, 6));
        assertEquals(0, WorkforcePlanner.quota(0, 40, 4), "Quota 0 in the config switches the profession off");
    }

    @Test void quotaRejectsInvalidInput() {
        assertThrows(IllegalArgumentException.class, () -> WorkforcePlanner.quota(-1, 8, 4));
        assertThrows(IllegalArgumentException.class, () -> WorkforcePlanner.quota(4, -1, 4));
        assertThrows(IllegalArgumentException.class, () -> WorkforcePlanner.quota(4, 8, 0));
    }

    @Test void craftersFollowTheNumberOfOrdersAndVolumeSaturates() {
        assertEquals(0, WorkforcePlanner.crafters(0));
        assertEquals(3, WorkforcePlanner.crafters(3), "One crafter per claimed order");
        assertEquals(1, new Demand(CRAFTER, WorkforcePlanner.crafters(3), 1).target(), "Quota caps the crafters");
        assertThrows(IllegalArgumentException.class, () -> WorkforcePlanner.crafters(-1));
        assertEquals(0, WorkforcePlanner.volume(java.util.stream.LongStream.empty()));
        assertEquals(70, WorkforcePlanner.volume(java.util.stream.LongStream.of(3, 64, 3)));
        assertEquals(Long.MAX_VALUE, WorkforcePlanner.volume(java.util.stream.LongStream.of(Long.MAX_VALUE, 5, Long.MAX_VALUE)));
        assertThrows(IllegalArgumentException.class, () -> WorkforcePlanner.volume(java.util.stream.LongStream.of(1, -1)));
    }

    /**
     * Маленькая деревня волны 4: три работника, спрос в порядке строитель → ремесленник → лесоруб → фермер. Работник
     * профессии без заказов уходит туда, где заказы не закрыты, по одному за проход и не чаще интервала.
     */
    @Test void threeWorkersTakeTurnsBetweenLumberjackAndCrafterByOrders() {
        var builder = worker(1, BUILDER);
        var farmer = worker(2, FARMER);
        // Заказы брёвен: третий житель — лесоруб; ремесленнику заказов нет.
        var logs = List.of(new Demand(BUILDER, 1, 1), new Demand(CRAFTER, WorkforcePlanner.crafters(0), 1),
                new Demand(LUMBERJACK, WorkforcePlanner.gatherers(3), 1), new Demand(FARMER, WorkforcePlanner.gatherers(16), 1));
        var steady = plan(List.of(builder, farmer, worker(3, LUMBERJACK)), logs);
        assertTrue(steady.assignments().isEmpty() && steady.unmet().isEmpty(), "Everyone has work: " + steady);
        // Брёвна на складе, есть заказ досок: лесоруб без заказов — избыток, он становится ремесленником.
        var planks = List.of(new Demand(BUILDER, 1, 1), new Demand(CRAFTER, WorkforcePlanner.crafters(1), 1),
                new Demand(LUMBERJACK, WorkforcePlanner.gatherers(0), 1), new Demand(FARMER, WorkforcePlanner.gatherers(16), 1));
        var toCrafter = WorkforcePlanner.plan(new Input(List.of(builder, farmer, worker(3, LUMBERJACK)), planks, 1000, WorkforcePlanner.NEVER, INTERVAL));
        assertEquals(List.of(new Assignment(id(3), LUMBERJACK, CRAFTER, Reason.REASSIGN)), toCrafter.assignments());
        // Доски сделаны, снова нужны брёвна: обратно не раньше интервала после первой смены.
        var crafter = worker(3, CRAFTER);
        var early = WorkforcePlanner.plan(new Input(List.of(builder, farmer, crafter), logs, 1000 + INTERVAL - 1, 1000, INTERVAL));
        assertTrue(early.assignments().isEmpty(), "Inside the interval the crafter stays: " + early);
        assertEquals(Map.of(LUMBERJACK, 1), early.unmet());
        var back = WorkforcePlanner.plan(new Input(List.of(builder, farmer, crafter), logs, 1000 + INTERVAL, 1000, INTERVAL));
        assertEquals(List.of(new Assignment(id(3), CRAFTER, LUMBERJACK, Reason.REASSIGN)), back.assignments());
        // Заказы и брёвен, и досок при трёх работниках: ремесленник важнее, рук не хватает фермеру — его и переводят.
        var both = List.of(new Demand(BUILDER, 1, 1), new Demand(CRAFTER, WorkforcePlanner.crafters(1), 1),
                new Demand(LUMBERJACK, WorkforcePlanner.gatherers(3), 1), new Demand(FARMER, WorkforcePlanner.gatherers(16), 1));
        var preempted = plan(List.of(builder, farmer, worker(3, LUMBERJACK)), both);
        assertEquals(List.of(new Assignment(id(2), FARMER, CRAFTER, Reason.REASSIGN)), preempted.assignments());
        assertEquals(Map.of(FARMER, 1), preempted.unmet());
        // Закреплённый командой лесоруб без заказов не трогается: ремесленником становится менее важный фермер.
        var pinned = plan(List.of(builder, farmer, new Citizen(id(3), LUMBERJACK, true, true)), planks);
        assertEquals(List.of(new Assignment(id(2), FARMER, CRAFTER, Reason.REASSIGN)), pinned.assignments());
        assertEquals(Map.of(FARMER, 1), pinned.unmet());
    }

    @Test void rejectsInvalidInput() {
        assertThrows(IllegalArgumentException.class, () -> new Input(List.of(free(1), free(1)), List.of(), 0, WorkforcePlanner.NEVER, 1));
        assertThrows(IllegalArgumentException.class, () -> new Input(List.of(),
                List.of(new Demand(FARMER, 1, 1), new Demand(FARMER, 2, 2)), 0, WorkforcePlanner.NEVER, 1));
        assertThrows(IllegalArgumentException.class, () -> new Demand(UNASSIGNED, 1, 1));
        assertThrows(IllegalArgumentException.class, () -> new Demand(BUILDER, -1, 1));
        assertThrows(IllegalArgumentException.class, () -> new Demand(BUILDER, 1, -1));
        assertThrows(IllegalArgumentException.class, () -> new Citizen(id(1), UNASSIGNED, false, true, UNASSIGNED));
        assertThrows(IllegalArgumentException.class, () -> new Input(List.of(), List.of(), 0, WorkforcePlanner.NEVER, -1));
    }
}
