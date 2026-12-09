package net.aulcolonies;

import net.aulcolonies.citizen.CitizenRoles;
import net.aulcolonies.citizen.Profession;
import net.aulcolonies.construction.HousingRule;
import net.aulcolonies.core.ModBootstrap;
import net.aulcolonies.core.ModConstants;
import net.aulcolonies.core.ServerSession;
import net.aulcolonies.integration.fabric.SettlementContainers;
import net.aulcolonies.village.Village;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.Marker;
import net.minecraft.world.level.block.Blocks;

/**
 * Выбор жилого чертежа планом развития на настоящем мире (2026-12-09): по нехватке кроватей {@code HousingRule.housingOrder}
 * выбирает чертёж из библиотеки, а {@code VillageDevelopment.evaluate} начинает именно его. Дома не достраиваются:
 * проверяется решение плана — какая стройка открыта (статус, чертёж, число кроватей).
 *
 * <p>Нехватка по {@link HousingRule}: запас {@code max(1, ceil(жителей / 4))} минус свободные кровати. Один житель сверх
 * кроватей при двух жителях и двух кроватях — нехватка 1; шесть жителей на двух кроватях — запас 2 и минус 4 свободных, то есть 6.
 */
public final class HousingChoiceGameTest {
    private static final String SMALL = "aul_colonies:small_cottage";
    private static final String STONE = "aul_colonies:stone_cottage";
    private static final String LONG = "aul_colonies:long_house";
    private static final String FAMILY = "aul_colonies:family_house";
    private static final int SCENARIO_TICKS = 100;

    /** Нехватка 1: первый дом — {@code small_cottage}; когда в деревне уже есть один построенный дом, — {@code stone_cottage}. */
    @GameTest(structure = ColonyArena.COLONY, maxTicks = SCENARIO_TICKS + 50, skyAccess = true)
    public void shortageOfOneStartsSmallCottageThenStoneCottage(GameTestHelper helper) {
        var scene = scene(helper, 64, 24, 2, 2, false);
        helper.runAtTickTime(5, () -> ColonyArena.checked(helper, () -> {
            var first = scene.evaluate(helper);
            helper.assertTrue(first.decision() == HousingRule.Decision.BUILD && first.input().residents() == 2 && first.input().beds() == 2
                            && HousingRule.shortage(first.input()) == 1,
                    "Shortage of one starts a house: " + first);
            var site = scene.site(helper);
            helper.assertTrue(site.blueprint().equals(SMALL), "The first house is the small cottage: " + site + " " + first.detail());
            // Дом закрыт и достроен: метка постройки, как после работы строителя; кровати прежние — нехватка по-прежнему 1.
            helper.assertTrue(scene.session().citizens().constructions().cancel(scene.village().id()).isPresent(), "Cancel the first site");
            mark(helper, scene.village(), SMALL, new BlockPos(10, ColonyArena.GROUND, 10));
            var second = scene.evaluate(helper);
            helper.assertTrue(second.decision() == HousingRule.Decision.BUILD && HousingRule.shortage(second.input()) == 1,
                    "Shortage of one starts the second house: " + second);
            var next = scene.site(helper);
            helper.assertTrue(next.blueprint().equals(STONE), "The second house is the stone cottage: " + next + " " + second.detail());
            ModConstants.LOGGER.info("[AUL Colonies test] Housing choice: shortage 1 -> {}, then (one built house) -> {}",
                    site.blueprint(), next.blueprint());
            scene.finish(helper);
            helper.succeed();
        }));
    }

    /** Нехватка 6 при месте под 13×7: строится {@code long_house} на шесть кроватей. */
    @GameTest(structure = ColonyArena.COLONY, maxTicks = SCENARIO_TICKS + 50, skyAccess = true)
    public void shortageOfSixStartsLongHouse(GameTestHelper helper) {
        var scene = scene(helper, 64, 24, 6, 2, false);
        helper.runAtTickTime(5, () -> ColonyArena.checked(helper, () -> {
            var plan = scene.evaluate(helper);
            helper.assertTrue(plan.decision() == HousingRule.Decision.BUILD && plan.input().residents() == 6 && plan.input().beds() == 2
                            && HousingRule.shortage(plan.input()) == 6,
                    "Six residents on two beds: shortage six: " + plan);
            var site = scene.site(helper);
            helper.assertTrue(site.blueprint().equals(LONG), "A shortage of six starts the long house: " + site + " " + plan.detail());
            ModConstants.LOGGER.info("[AUL Colonies test] Housing choice: shortage 6 -> {}: {}", site.blueprint(), plan.detail());
            scene.finish(helper);
            helper.succeed();
        }));
    }

    /**
     * Нехватка 6, но пол всего 12×12: под 13×7 места нет ни в одном повороте. План пробует по порядку чертежи
     * ({@code long_house}, затем {@code family_house}) и начинает первый, для которого участок нашёлся, — {@code family_house}.
     */
    @GameTest(structure = ColonyArena.COLONY, maxTicks = SCENARIO_TICKS + 50, skyAccess = true)
    public void shortageOfSixWithoutRoomForLongHouseStartsFamilyHouse(GameTestHelper helper) {
        var scene = scene(helper, 12, 16, 6, 2, true);
        helper.runAtTickTime(5, () -> ColonyArena.checked(helper, () -> {
            var plan = scene.evaluate(helper);
            helper.assertTrue(plan.decision() == HousingRule.Decision.BUILD && HousingRule.shortage(plan.input()) == 6, "Shortage six: " + plan);
            helper.assertTrue(plan.detail().startsWith(LONG + ": участок не найден"), "No plot for the long house: " + plan.detail());
            var site = scene.site(helper);
            helper.assertTrue(site.blueprint().equals(FAMILY), "The family house is started instead: " + site + " " + plan.detail());
            ModConstants.LOGGER.info("[AUL Colonies test] Housing choice: shortage 6 and no room for 13x7 -> {}: {}", site.blueprint(), plan.detail());
            scene.finish(helper);
            helper.succeed();
        }));
    }

    // --- вспомогательное ---

    private record Scene(ModBootstrap bootstrap, ServerSession session, Village village) {
        net.aulcolonies.integration.fabric.VillageDevelopment.Plan evaluate(GameTestHelper helper) {
            var server = helper.getLevel().getServer();
            return bootstrap.development(server).orElseThrow().evaluate(server, session, bootstrap.economy(server).orElseThrow(), village);
        }

        net.aulcolonies.integration.fabric.ConstructionSites.Status site(GameTestHelper helper) {
            var statuses = session.citizens().constructions().statuses(helper.getLevel(), village.id());
            helper.assertTrue(statuses.size() == 1, "One open site: " + statuses);
            return statuses.getFirst();
        }

        void finish(GameTestHelper helper) {
            var level = helper.getLevel();
            var box = helper.getBounds().inflate(2);
            for (var marker : level.getEntitiesOfClass(Marker.class, box, marker -> marker.getTags().contains("aul_colonies.building"))) marker.discard();
            bootstrap.stop(level.getServer());
            ColonyArena.release(helper);
        }
    }

    /**
     * Деревня: закреплённый строитель и {@code residents − 1} жителей без ИИ, {@code beds} ванильных кроватей и пустой склад.
     * Без {@code cramped} пол 64×64, деревня с центром в середине, жители и кровати — в южной полосе внутри территории.
     * С {@code cramped} пол главного участка всего {@code floor × floor}, а жители, кровати и склад стоят на отдельной
     * площадке справа через пустой промежуток: под них участок не отдаётся, но и места под большой дом на полу нет.
     */
    private static Scene scene(GameTestHelper helper, int floor, int radius, int residents, int beds, boolean cramped) {
        var level = helper.getLevel();
        var server = level.getServer();
        ColonyArena.floor(helper, cramped ? floor : 64, cramped ? floor : 64, Blocks.GRASS_BLOCK);
        int centerX = cramped ? floor + 4 : 32, centerZ = cramped ? 6 : 32;
        int rx = cramped ? floor + 5 : 22, rz = cramped ? 7 : 50;
        if (cramped) {
            for (int x = floor + 4; x <= floor + 14; x++) for (int z = 2; z <= 8; z++) {
                helper.setBlock(new BlockPos(x, ColonyArena.FLOOR - 1, z), Blocks.STONE);
                helper.setBlock(new BlockPos(x, ColonyArena.FLOOR, z), Blocks.GRASS_BLOCK);
            }
        }
        var config = ColonyArena.noQuotas();
        var bootstrap = new ModBootstrap(config, "1.0", "1.21.11", ignored -> new ServerSession(config));
        bootstrap.start(server);
        var session = bootstrap.session(server).orElseThrow();
        var village = ColonyArena.village(helper, centerX, centerZ, radius);
        session.villages().register(village);
        var chestRel = new BlockPos(rx + 9, ColonyArena.GROUND, rz - 1);
        helper.setBlock(chestRel, Blocks.CHEST);
        var registration = SettlementContainers.register(level, village, session.warehouses(), helper.absolutePos(chestRel));
        helper.assertTrue(registration.outcome().success(), "Chest must be registered: " + registration);
        for (int i = 0; i < beds; i++) ColonyArena.bed(helper, rx + i * 2, rz - 2);
        for (int i = 0; i < residents; i++) {
            var citizen = ColonyArena.villager(helper, rx + i * 2, rz, false);
            CitizenRoles.setHome(citizen, village.id());
            if (i == 0) {
                CitizenRoles.set(citizen, Profession.BUILDER);
                CitizenRoles.setPinned(citizen, true);
            }
        }
        return new Scene(bootstrap, session, village);
    }

    private static void mark(GameTestHelper helper, Village village, String blueprint, BlockPos relative) {
        var level = helper.getLevel();
        var at = helper.absolutePos(relative);
        var marker = EntityType.MARKER.create(level, EntitySpawnReason.TRIGGERED);
        marker.setPos(at.getX() + 0.5, at.getY(), at.getZ() + 0.5);
        marker.addTag("aul_colonies.building");
        marker.addTag("aul_colonies.building.village." + village.id().value());
        marker.addTag("aul_colonies.building.blueprint." + blueprint);
        marker.addTag("aul_colonies.building.turns.0");
        level.addFreshEntity(marker);
    }
}
