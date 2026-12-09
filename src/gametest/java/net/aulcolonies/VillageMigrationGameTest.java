package net.aulcolonies;

import net.aulcolonies.citizen.CitizenRoles;
import net.aulcolonies.core.ModBootstrap;
import net.aulcolonies.core.ModConstants;
import net.aulcolonies.core.ServerSession;
import net.aulcolonies.integration.fabric.CitizenController;
import net.aulcolonies.integration.fabric.SettlementContainers;
import net.aulcolonies.integration.fabric.VillageGovernance;
import net.aulcolonies.integration.fabric.VillageMigration;
import net.aulcolonies.village.Village;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.core.GlobalPos;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.ai.village.poi.PoiManager;
import net.minecraft.world.entity.ai.village.poi.PoiTypes;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.ChestBlockEntity;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Переселение R9 ({@link VillageMigration}) через настоящие интервалы: свой экземпляр переселения тикается рядом с
 * {@link ModBootstrap#tick} тестовой сессии. Проверка зовёт жителя на 600-м тике (середина интервала 1200), ведение —
 * раз в 100 тиков. План развития и решение мэра принимающей деревни вычисляются сразу на первом тике, а не через
 * интервалы 1200 и 24000: иначе переселение дождалось бы их следующей проверки.
 *
 * <p>Каждый сценарий — в своём тестовом окружении ({@code test_environment}, утро): отдельным пакетом, не одновременно
 * с другими. Иначе обход {@code adopt} переселения соседнего сценария снял бы тег переселенца, чьей цели нет в его
 * сессии (в игре сессия одна, и такой тег действительно ничейный), и забрал бы жителя себе.
 *
 * <p>Квоты ролей нулевые ({@link ColonyArena#noQuotas}): переселение берёт только жителя без роли, а планировщик рабочей
 * силы иначе раздал бы роли лесоруба и фермера всем свободным. Жители, которые не должны двигаться, — без ИИ.
 */
public final class VillageMigrationGameTest {
    private static final int TICKS = 2600;
    private static final int RADIUS = 7;

    /**
     * Бездомный житель в 24 блоках от центра деревни со свободными кроватями и едой: на проверке он получает тег
     * переселения, идёт в деревню, на месте тег снимается, домашняя деревня — эта, и он занимает одну из её кроватей.
     *
     * <p>Пока проверки не было, у бездомного нет ИИ: ванильный {@code AcquirePoi} сам занял бы свободную кровать в 48 блоках,
     * и житель перестал бы быть бездомным. Сценарий представляет жителя дальше досягаемости ванильного поиска кровати.
     */
    @GameTest(structure = ColonyArena.COLONY, environment = "aul_colonies_test:migration_homeless", maxTicks = TICKS + 100, skyAccess = true)
    public void homelessVillagerMovesInAndTakesAFreeBed(GameTestHelper helper) {
        var level = helper.getLevel();
        var server = level.getServer();
        ColonyArena.floor(helper, 64, 64, Blocks.STONE);
        var bootstrap = new ModBootstrap(ColonyArena.noQuotas(), "1.0", "1.21.11", ignored -> new ServerSession(ColonyArena.noQuotas()));
        bootstrap.start(server);
        var session = bootstrap.session(server).orElseThrow();
        var village = ColonyArena.village(helper, 20, 32, RADIUS);
        session.villages().register(village);
        var beds = List.of(ColonyArena.bed(helper, 17, 28), ColonyArena.bed(helper, 20, 28), ColonyArena.bed(helper, 23, 28));
        stockFood(helper, session, village, new BlockPos(20, ColonyArena.GROUND, 36));
        var resident = ColonyArena.villager(helper, 17, 34, false);
        var homeless = ColonyArena.villager(helper, 44, 32, false);
        var migration = VillageMigration.create(bootstrap);

        var tagged = new AtomicInteger(-1);
        var arrived = new AtomicInteger(-1);
        var housed = new AtomicInteger(-1);
        var finished = new AtomicBoolean();
        for (int tick = 1; tick <= TICKS; tick++) {
            int now = tick;
            helper.runAtTickTime(tick, () -> ColonyArena.guard(helper, () -> {
                if (finished.get()) return;
                bootstrap.tick(server);
                migration.tick(server);
                if (now == 1) prepare(server, session, bootstrap, village, 1, 3);
                if (tagged.get() < 0 && migrating(homeless, village)) {
                    helper.assertTrue(now == VillageMigration.CHECK_TICKS / 2, "The call comes at the first check, tick " + now);
                    helper.assertTrue(!migrating(resident, village), "The resident stays");
                    tagged.set(now);
                    homeless.setNoAi(false);
                }
                if (tagged.get() >= 0 && arrived.get() < 0 && !migrating(homeless, village)) {
                    arrived.set(now);
                    helper.assertTrue(CitizenController.inside(village, homeless.getBlockX(), homeless.getBlockZ()),
                            "Tag removed only inside the territory: " + homeless.blockPosition());
                    helper.assertTrue(CitizenRoles.home(homeless).orElse(null) != null && CitizenRoles.home(homeless).get().equals(village.id()),
                            "Home tag must be the village: " + homeless.getTags());
                }
                var home = homeless.getBrain().getMemory(MemoryModuleType.HOME).orElse(null);
                if (arrived.get() >= 0 && housed.get() < 0 && home != null) {
                    helper.assertTrue(beds.contains(home.pos()), "The migrant must sleep in a bed of the village: " + home);
                    housed.set(now);
                }
            }));
        }
        helper.succeedWhen(() -> ColonyArena.checked(helper, () -> {
            helper.assertTrue(housed.get() >= 0, "Migration not finished: tagged " + tagged + ", arrived " + arrived + ", at "
                    + homeless.blockPosition() + ", tags " + homeless.getTags() + ", home " + homeless.getBrain().getMemory(MemoryModuleType.HOME));
            helper.assertTrue(CitizenRoles.belongs(homeless, village.id()), "The migrant belongs to the village");
            long occupied = level.getPoiManager().getInRange(type -> type.is(PoiTypes.HOME), helper.absolutePos(new BlockPos(20, ColonyArena.GROUND, 32)),
                    RADIUS, PoiManager.Occupancy.IS_OCCUPIED).count();
            helper.assertTrue(occupied == 1, "Exactly one bed taken, got " + occupied);
            finished.set(true);
            ModConstants.LOGGER.info("[AUL Colonies test] R9 homeless: tagged at tick {}, arrived at tick {}, bed at tick {}",
                    tagged.get(), arrived.get(), housed.get());
            bootstrap.stop(server);
            ColonyArena.release(helper);
        }));
    }

    /**
     * Две деревни в 30 блоках: переполненная B (5 взрослых, 1 кровать) отдаёт жителя без роли в A (3 кровати, 1 житель,
     * еда). Уходит только незакреплённый житель; на месте прежняя кровать в B освобождается (POI свободен), тег дома — A.
     */
    @GameTest(structure = ColonyArena.COLONY, environment = "aul_colonies_test:migration_donor", maxTicks = TICKS + 100, skyAccess = true)
    public void crowdedNeighbourGivesAnUnassignedVillagerAndHisOldBedIsReleased(GameTestHelper helper) {
        var level = helper.getLevel();
        var server = level.getServer();
        ColonyArena.floor(helper, 64, 64, Blocks.STONE);
        var bootstrap = new ModBootstrap(ColonyArena.noQuotas(), "1.0", "1.21.11", ignored -> new ServerSession(ColonyArena.noQuotas()));
        bootstrap.start(server);
        var session = bootstrap.session(server).orElseThrow();
        var target = ColonyArena.village(helper, 16, 32, RADIUS);
        var crowded = ColonyArena.village(helper, 46, 32, RADIUS);
        session.villages().register(target);
        session.villages().register(crowded);
        var beds = List.of(ColonyArena.bed(helper, 13, 28), ColonyArena.bed(helper, 16, 28), ColonyArena.bed(helper, 19, 28));
        stockFood(helper, session, target, new BlockPos(16, ColonyArena.GROUND, 36));
        ColonyArena.villager(helper, 13, 34, false);

        var oldBed = ColonyArena.bed(helper, 46, 27);
        var pinned = new ArrayList<Villager>();
        for (int i = 0; i < 4; i++) {
            var villager = ColonyArena.villager(helper, 43 + i * 2, 35, false);
            CitizenRoles.setPinned(villager, true);
            pinned.add(villager);
        }
        // Мэр B — закреплённый житель: действующий мэр сохраняет должность, и проверка «мэр не уходит» детерминирована.
        pinned.getFirst().addTag(VillageGovernance.MAYOR_TAG);
        var donor = ColonyArena.villager(helper, 46, 31, false);
        var claimed = level.getPoiManager().take(type -> type.is(PoiTypes.HOME), (type, pos) -> pos.equals(oldBed), oldBed, 1);
        helper.assertTrue(claimed.isPresent(), "The donor must own the bed in B");
        donor.getBrain().setMemory(MemoryModuleType.HOME, GlobalPos.of(level.dimension(), oldBed));
        var migration = VillageMigration.create(bootstrap);

        var tagged = new AtomicInteger(-1);
        var arrived = new AtomicInteger(-1);
        var housed = new AtomicInteger(-1);
        var finished = new AtomicBoolean();
        for (int tick = 1; tick <= TICKS; tick++) {
            int now = tick;
            helper.runAtTickTime(tick, () -> ColonyArena.guard(helper, () -> {
                if (finished.get()) return;
                bootstrap.tick(server);
                migration.tick(server);
                if (now == 1) {
                    prepare(server, session, bootstrap, target, 1, 3);
                    var plan = bootstrap.development(server).orElseThrow().evaluate(server, session, bootstrap.economy(server).orElseThrow(), crowded);
                    helper.assertTrue(plan.input().residents() == 5 && plan.input().beds() == 1, "Crowded B: " + plan);
                }
                if (tagged.get() < 0 && migrating(donor, target)) {
                    helper.assertTrue(now == VillageMigration.CHECK_TICKS / 2, "The call comes at the first check, tick " + now);
                    tagged.set(now);
                    donor.setNoAi(false);
                }
                for (var villager : pinned) helper.assertTrue(!migrating(villager, target), "Pinned villagers stay in B");
                if (tagged.get() >= 0 && arrived.get() < 0 && !migrating(donor, target)) {
                    arrived.set(now);
                    helper.assertTrue(CitizenController.inside(target, donor.getBlockX(), donor.getBlockZ()), "Arrived inside A: " + donor.blockPosition());
                    helper.assertTrue(CitizenRoles.home(donor).filter(target.id()::equals).isPresent(), "Home tag must be A: " + donor.getTags());
                    // Прежняя кровать свободна в тот же тик: ванильный распорядок ещё не успел занять её снова.
                    long free = level.getPoiManager().getInRange(type -> type.is(PoiTypes.HOME), oldBed, 0, PoiManager.Occupancy.HAS_SPACE).count();
                    helper.assertTrue(free == 1, "The old bed in B must be released on arrival");
                    helper.assertTrue(donor.getBrain().getMemory(MemoryModuleType.HOME).isEmpty(), "The old home memory is erased");
                }
                var home = donor.getBrain().getMemory(MemoryModuleType.HOME).orElse(null);
                if (arrived.get() >= 0 && housed.get() < 0 && home != null && beds.contains(home.pos())) housed.set(now);
            }));
        }
        helper.succeedWhen(() -> ColonyArena.checked(helper, () -> {
            helper.assertTrue(housed.get() >= 0, "Migration not finished: tagged " + tagged + ", arrived " + arrived + ", at "
                    + donor.blockPosition() + ", tags " + donor.getTags() + ", home " + donor.getBrain().getMemory(MemoryModuleType.HOME));
            helper.assertTrue(CitizenController.residents(level, crowded).size() == 4, "Four villagers stay in B");
            helper.assertTrue(CitizenRoles.belongs(donor, target.id()) && !CitizenRoles.belongs(donor, crowded.id()), "The migrant belongs to A, not B");
            finished.set(true);
            ModConstants.LOGGER.info("[AUL Colonies test] R9 donor: tagged at tick {}, arrived at tick {} (old bed released), bed in A at tick {}",
                    tagged.get(), arrived.get(), housed.get());
            bootstrap.stop(server);
            ColonyArena.release(helper);
        }));
    }

    /** Сундук склада с 64 хлебами (норма еды — 4 на жителя). */
    private static void stockFood(GameTestHelper helper, ServerSession session, Village village, BlockPos chest) {
        helper.setBlock(chest, Blocks.CHEST);
        var absolute = helper.absolutePos(chest);
        helper.assertTrue(SettlementContainers.register(helper.getLevel(), village, session.warehouses(), absolute).outcome().success(),
                "Chest must be registered");
        ((ChestBlockEntity) helper.getLevel().getBlockEntity(absolute)).setItem(0, new ItemStack(Items.BREAD, 64));
    }

    /** План развития и решение мэра принимающей деревни сразу, без ожидания их интервалов. */
    private static void prepare(net.minecraft.server.MinecraftServer server, ServerSession session, ModBootstrap bootstrap, Village village,
                                int residents, int beds) {
        var economy = bootstrap.economy(server).orElseThrow();
        var plan = bootstrap.development(server).orElseThrow().evaluate(server, session, economy, village);
        if (plan.input().residents() != residents || plan.input().beds() != beds || !plan.input().territoryLoaded()) {
            throw new IllegalStateException("Unexpected plan of the receiving village: " + plan);
        }
        var level = server.getLevel(net.minecraft.resources.ResourceKey.create(net.minecraft.core.registries.Registries.DIMENSION,
                net.minecraft.resources.Identifier.parse(village.center().dimension())));
        var report = economy.governance().evaluate(level, session, economy, village);
        if (report.isEmpty() || report.get().input().food() < report.get().input().foodNorm()) {
            throw new IllegalStateException("The receiving village needs a mayor and food: " + report);
        }
    }

    private static boolean migrating(Villager villager, Village target) {
        return villager.getTags().contains("aul_colonies.migrant." + target.id().value());
    }
}
