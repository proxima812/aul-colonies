package net.aulcolonies;

import net.aulcolonies.citizen.CitizenRoles;
import net.aulcolonies.citizen.Profession;
import net.aulcolonies.config.AulConfig;
import net.aulcolonies.core.ModBootstrap;
import net.aulcolonies.core.ModConstants;
import net.aulcolonies.core.ServerSession;
import net.aulcolonies.integration.fabric.CitizenController;
import net.aulcolonies.integration.fabric.SettlementContainers;
import net.aulcolonies.integration.fabric.VillageRoads;
import net.aulcolonies.village.Village;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.ChestBlockEntity;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Дороги между деревнями (этап 7.2: {@code VillageRoads}, {@code RoadPlanner}, {@code RoadWork}) на настоящем пути
 * {@link ModBootstrap#tick}. Две деревни в 40 блоках на травяном полу приподнятой арены; у первой кроватей хватает, стройки
 * нет, а строитель закреплён командой. План развития первой деревни вычисляется на втором тике (а не через интервал
 * 1200), дальше поиск пути и работа идут сами.
 */
public final class VillageRoadsGameTest {
    private static final int TICKS = 3000;
    private static final int RADIUS = 6;
    private static final int A_X = 12;
    private static final int B_X = 52;
    private static final int Z = 32;
    /** Пруд поперёк прямой между деревнями: x 28..32, z 25..39. */
    private static final int POND_X0 = 28, POND_X1 = 32, POND_Z0 = 25, POND_Z1 = 39;
    /** Полоса снега (один слой) поперёк всей арены. */
    private static final int SNOW_X0 = 22, SNOW_X1 = 23;
    private static final BlockPos CHEST = new BlockPos(A_X, ColonyArena.GROUND, Z + 3);

    private record World(ModBootstrap bootstrap, ServerSession session, Village from, Village to, Villager builder, ChestBlockEntity chest) {}

    /**
     * Строитель берёт деревянную лопату со склада, проходит путь в обход пруда и делает траву тропой. Проверки: тропа —
     * одна связная полоса от края первой деревни до территории второй, вода не тронута, износ лопаты равен числу клеток,
     * снег над клетками срублен и стал снежками (в инвентаре или на складе), других блоков не появилось, метка дороги
     * получила тег готовности, вторая деревня дорогу обратно не прокладывает.
     */
    @GameTest(structure = ColonyArena.COLONY, maxTicks = TICKS + 100, skyAccess = true)
    public void builderPavesAPathAroundThePondWithAWearingShovel(GameTestHelper helper) {
        var world = world(helper, true);
        var level = helper.getLevel();
        var server = level.getServer();
        int grassBefore = count(helper, Blocks.GRASS_BLOCK);
        int waterBefore = count(helper, Blocks.WATER);
        var snowBefore = positions(helper, Blocks.SNOW, ColonyArena.GROUND);
        var roads = world.session().citizens().constructions().roads();

        var plannedAt = new AtomicInteger(-1);
        var tookAt = new AtomicInteger(-1);
        var firstPathAt = new AtomicInteger(-1);
        var doneAt = new AtomicInteger(-1);
        var percents = new ArrayList<Integer>();
        var finished = new AtomicBoolean();
        for (int tick = 1; tick <= TICKS; tick++) {
            int now = tick;
            helper.runAtTickTime(tick, () -> ColonyArena.guard(helper, () -> {
                if (finished.get()) return;
                world.bootstrap().tick(server);
                if (now == 2) evaluate(helper, world);
                var status = roads.status(world.from().id()).orElse(null);
                if (plannedAt.get() < 0 && status != null && status.state() == VillageRoads.State.BUILDING) plannedAt.set(now);
                if (status != null && status.state() == VillageRoads.State.BUILDING && (percents.isEmpty() || percents.getLast() != status.percent())) {
                    helper.assertTrue(percents.isEmpty() || percents.getLast() < status.percent(), "Progress only grows: " + percents + " → " + status);
                    percents.add(status.percent());
                }
                if (tookAt.get() < 0 && world.builder().getInventory().countItem(Items.WOODEN_SHOVEL) == 1) tookAt.set(now);
                if (firstPathAt.get() < 0 && !positions(helper, Blocks.DIRT_PATH, ColonyArena.FLOOR).isEmpty()) {
                    helper.assertTrue(tookAt.get() >= 0, "No path before the shovel");
                    firstPathAt.set(now);
                }
                if (doneAt.get() < 0 && plannedAt.get() >= 0 && status == null && roads.done(level, world.from()).contains(world.to().id())) {
                    doneAt.set(now);
                }
            }));
        }
        helper.succeedWhen(() -> ColonyArena.checked(helper, () -> {
            helper.assertTrue(doneAt.get() >= 0, "Road not finished: planned " + plannedAt + ", shovel " + tookAt + ", first path " + firstPathAt
                    + ", status " + roads.status(world.from().id()) + ", paths " + count(helper, Blocks.DIRT_PATH) + ", builder at "
                    + world.builder().blockPosition() + " " + ColonyArena.contents(world.builder().getInventory()));
            var path = positions(helper, Blocks.DIRT_PATH, ColonyArena.FLOOR);
            int cells = path.size();
            helper.assertTrue(cells > 0 && count(helper, Blocks.DIRT_PATH) == cells, "Path only on the top layer of the floor: " + cells);
            helper.assertTrue(count(helper, Blocks.GRASS_BLOCK) + cells == grassBefore, "Path is the same grass, nothing placed from the air");
            helper.assertTrue(count(helper, Blocks.WATER) == waterBefore, "The pond is untouched");
            assertConnected(helper, world, path);
            // Износ: одна единица прочности за клетку тропы.
            var shovel = shovel(world);
            helper.assertTrue(!shovel.isEmpty() && shovel.getDamageValue() == cells, "Shovel wear must equal " + cells + " cells, got "
                    + (shovel.isEmpty() ? "no shovel" : shovel.getDamageValue()));
            // Снег над клетками срублен лопатой: каждый срубленный слой стал снежком, снег вне тропы остался.
            var snowAfter = positions(helper, Blocks.SNOW, ColonyArena.GROUND);
            var cut = new HashSet<>(snowBefore);
            cut.removeAll(snowAfter);
            helper.assertTrue(!cut.isEmpty() && snowBefore.containsAll(snowAfter), "Snow must be cut only on the road");
            for (var pos : cut) helper.assertTrue(path.contains(pos.below()), "Snow cut off the road at " + pos);
            long snowballs = ColonyArena.contents(world.builder().getInventory()).getOrDefault("minecraft:snowball", 0L)
                    + ColonyArena.contents(world.chest()).getOrDefault("minecraft:snowball", 0L)
                    + ColonyArena.dropped(helper).getOrDefault("minecraft:snowball", 0L);
            helper.assertTrue(snowballs == cut.size(), "Snowballs " + snowballs + " for " + cut.size() + " cut layers");
            // Метка дороги у начала с тегами пары и готовности; вторая деревня обратно не прокладывает.
            var markers = level.getEntities(EntityType.MARKER, helper.getBounds(), marker -> marker.getTags().contains("aul_colonies.road"));
            helper.assertTrue(markers.size() == 1 && markers.getFirst().getTags().containsAll(List.of(
                            "aul_colonies.road.village." + world.from().id().value(), "aul_colonies.road.to." + world.to().id().value(), "aul_colonies.road.done")),
                    "One finished road marker: " + markers.stream().map(marker -> marker.getTags()).toList());
            helper.assertTrue(roads.status(world.to().id()).isEmpty() && !roads.pending(world.to().id()), "No road back from the second village");
            helper.assertTrue(percents.size() > 2, "Progress must be visible: " + percents);
            finished.set(true);
            ModConstants.LOGGER.info("[AUL Colonies test] Road: planned at tick {}, shovel at tick {}, first path at tick {}, done at tick {};"
                            + " {} cells, shovel damage {}, snow cut {}, progress {}", plannedAt.get(), tookAt.get(), firstPathAt.get(), doneAt.get(),
                    cells, shovel.getDamageValue(), cut.size(), percents);
            world.bootstrap().stop(server);
            ColonyArena.release(helper);
        }));
    }

    /**
     * Лопаты на складе нет: путь найден, но строитель стоит — причина «нет лопаты», ни одной клетки тропы. После того как
     * лопату положили на склад, строитель берёт её и работа продолжается.
     */
    @GameTest(structure = ColonyArena.COLONY, maxTicks = 1400, skyAccess = true)
    public void withoutAShovelTheRoadPausesUntilOneAppears(GameTestHelper helper) {
        var world = world(helper, false);
        var level = helper.getLevel();
        var server = level.getServer();
        var roads = world.session().citizens().constructions().roads();
        int stock = 600;
        var resumedAt = new AtomicInteger(-1);
        var finished = new AtomicBoolean();
        for (int tick = 1; tick <= 1300; tick++) {
            int now = tick;
            helper.runAtTickTime(tick, () -> ColonyArena.guard(helper, () -> {
                if (finished.get()) return;
                world.bootstrap().tick(server);
                if (now == 2) evaluate(helper, world);
                if (now < stock) {
                    helper.assertTrue(positions(helper, Blocks.DIRT_PATH, ColonyArena.FLOOR).isEmpty(), "No path without a shovel");
                } else if (now == stock) {
                    var status = roads.status(world.from().id()).orElseThrow();
                    helper.assertTrue(status.state() == VillageRoads.State.BUILDING && status.percent() == 0 && status.reason().equals("нет лопаты"),
                            "Road must pause without a shovel: " + status);
                    world.chest().setItem(0, new ItemStack(Items.WOODEN_SHOVEL));
                } else if (resumedAt.get() < 0 && !positions(helper, Blocks.DIRT_PATH, ColonyArena.FLOOR).isEmpty()) {
                    resumedAt.set(now);
                }
            }));
        }
        helper.succeedWhen(() -> ColonyArena.checked(helper, () -> {
            helper.assertTrue(resumedAt.get() > stock, "Work must resume after the shovel appeared: " + roads.status(world.from().id()));
            var shovel = shovel(world);
            helper.assertTrue(!shovel.isEmpty() && shovel.getDamageValue() == count(helper, Blocks.DIRT_PATH), "Wear follows the path cells");
            helper.assertTrue(roads.status(world.from().id()).map(status -> status.reason().isEmpty()).orElse(true), "Pause reason cleared");
            finished.set(true);
            ModConstants.LOGGER.info("[AUL Colonies test] Road without a shovel: paused until tick {}, first path at tick {}", stock, resumedAt.get());
            world.bootstrap().stop(server);
            ColonyArena.release(helper);
        }));
    }

    /**
     * Рестарт посреди дороги: сессия мода перезапускается через изолированный файл сохранений, когда тропа готова на 40%.
     * Дорога живёт только в памяти сессии; новая сессия на первом плане развития выбирает того же соседа по метке без тега
     * готовности, ищет путь заново, и курсор проходит готовое начало: процент не обнуляется. Строитель вне территории
     * (на дороге) с лопатой в инвентаре доделывает дорогу той же лопатой; новая метка не появляется, тропа — одна полоса.
     */
    @GameTest(structure = ColonyArena.COLONY, maxTicks = TICKS + 100, skyAccess = true)
    public void restartMidRoadKeepsTheDonePartAndFinishesTheRoad(GameTestHelper helper) {
        var file = SessionFile.create(helper, AulConfig.defaults(), "road-restart");
        var world = world(helper, true, file);
        var level = helper.getLevel();
        var server = level.getServer();
        int grassBefore = count(helper, Blocks.GRASS_BLOCK);
        var bootstrap = new java.util.concurrent.atomic.AtomicReference<>(world.bootstrap());

        var restartedAt = new AtomicInteger(-1);
        var before = new AtomicInteger(-1);
        var cellsBefore = new AtomicInteger(-1);
        var resumedPercent = new AtomicInteger(-1);
        var resumedAt = new AtomicInteger(-1);
        var doneAt = new AtomicInteger(-1);
        var finished = new AtomicBoolean();
        for (int tick = 1; tick <= TICKS; tick++) {
            int now = tick;
            helper.runAtTickTime(tick, () -> ColonyArena.guard(helper, () -> {
                if (finished.get()) return;
                bootstrap.get().tick(server);
                var session = bootstrap.get().session(server).orElseThrow();
                var roads = session.citizens().constructions().roads();
                if (now == 2) evaluate(helper, world);
                var status = roads.status(world.from().id()).orElse(null);
                helper.assertTrue(markers(helper).size() <= 1, "One road marker at most: " + markers(helper).size());
                if (restartedAt.get() < 0) {
                    if (status == null || status.state() != VillageRoads.State.BUILDING || status.percent() < 40) return;
                    before.set(status.percent());
                    cellsBefore.set(positions(helper, Blocks.DIRT_PATH, ColonyArena.FLOOR).size());
                    helper.assertTrue(world.builder().getInventory().countItem(Items.WOODEN_SHOVEL) == 1
                            && !CitizenController.inside(world.from(), world.builder().getBlockX(), world.builder().getBlockZ()),
                            "The builder is on the road with the shovel: " + world.builder().blockPosition());
                    bootstrap.set(file.restart(bootstrap.get()));
                    restartedAt.set(now);
                    return;
                }
                if (now == restartedAt.get() + 1) {
                    var next = bootstrap.get().session(server).orElseThrow();
                    var plan = bootstrap.get().development(server).orElseThrow().evaluate(server, next, bootstrap.get().economy(server).orElseThrow(),
                            next.villages().find(world.from().id()).orElseThrow());
                    helper.assertTrue(plan.detail().startsWith("дорога") && next.citizens().constructions().roads().pending(world.from().id()),
                            "The new session picks the same road: " + plan);
                    return;
                }
                if (resumedPercent.get() < 0 && status != null && status.state() == VillageRoads.State.BUILDING) {
                    helper.assertTrue(status.target().equals(world.to().id()), "Same neighbour: " + status);
                    resumedPercent.set(status.percent());
                }
                if (resumedAt.get() < 0 && positions(helper, Blocks.DIRT_PATH, ColonyArena.FLOOR).size() > cellsBefore.get()) resumedAt.set(now);
                if (doneAt.get() < 0 && status == null && roads.done(level, world.from()).contains(world.to().id())) doneAt.set(now);
            }));
        }
        helper.succeedWhen(() -> ColonyArena.checked(helper, () -> {
            var roads = bootstrap.get().session(server).orElseThrow().citizens().constructions().roads();
            helper.assertTrue(restartedAt.get() >= 0 && doneAt.get() >= 0, "Road not finished after the restart: restart " + restartedAt
                    + " at " + before + "%, resumed " + resumedPercent + "% at tick " + resumedAt + ", status " + roads.status(world.from().id())
                    + ", builder at " + world.builder().blockPosition() + " " + world.builder().getTags());
            helper.assertTrue(resumedPercent.get() >= before.get(), "The done part is kept: " + before + "% before, " + resumedPercent + "% after");
            // Строитель на дороге вне территории: новая сессия подхватывает его обходом работников вне территории (раз в 400 тиков).
            helper.assertTrue(resumedAt.get() - restartedAt.get() <= 700, "The builder off the territory resumes soon after the restart: next cell at tick "
                    + resumedAt + ", restart at tick " + restartedAt);
            var path = positions(helper, Blocks.DIRT_PATH, ColonyArena.FLOOR);
            int cells = path.size();
            helper.assertTrue(count(helper, Blocks.GRASS_BLOCK) + cells == grassBefore, "Path is the same grass");
            assertConnected(helper, world, path);
            var shovel = shovel(world);
            helper.assertTrue(!shovel.isEmpty() && shovel.getDamageValue() == cells, "One shovel for the whole road: wear "
                    + (shovel.isEmpty() ? "no shovel" : shovel.getDamageValue()) + ", cells " + cells);
            var markers = markers(helper);
            helper.assertTrue(markers.size() == 1 && markers.getFirst().getTags().contains("aul_colonies.road.done"), "The same marker is finished: "
                    + markers.stream().map(marker -> marker.getTags()).toList());
            finished.set(true);
            ModConstants.LOGGER.info("[AUL Colonies test] Road restart: restart at tick {} at {}% ({} cells), new session resumed at {}%,"
                            + " next cell at tick {}, done at tick {}; {} cells, shovel damage {}", restartedAt.get(), before.get(), cellsBefore.get(),
                    resumedPercent.get(), resumedAt.get(), doneAt.get(), cells, shovel.getDamageValue());
            bootstrap.get().stop(server);
            file.close();
            ColonyArena.release(helper);
        }));
    }

    private static List<net.minecraft.world.entity.Marker> markers(GameTestHelper helper) {
        return helper.getLevel().getEntities(EntityType.MARKER, helper.getBounds(), marker -> marker.getTags().contains("aul_colonies.road"));
    }

    // --- окружение ---

    /** Арена: травяной пол, пруд, полоса снега, две деревни, у первой две кровати, сундук и закреплённый строитель. */
    private static World world(GameTestHelper helper, boolean shovel) {
        return world(helper, shovel, null);
    }

    /** То же; {@code file != null} — сессия поверх изолированного файла сохранений (сценарий рестарта). */
    private static World world(GameTestHelper helper, boolean shovel, SessionFile file) {
        var level = helper.getLevel();
        var server = level.getServer();
        ColonyArena.daylight(helper, TICKS);
        ColonyArena.floor(helper, 64, 64, Blocks.GRASS_BLOCK);
        for (int x = POND_X0; x <= POND_X1; x++) for (int z = POND_Z0; z <= POND_Z1; z++) {
            helper.setBlock(new BlockPos(x, ColonyArena.FLOOR, z), Blocks.WATER);
        }
        for (int x = SNOW_X0; x <= SNOW_X1; x++) for (int z = 1; z < 63; z++) {
            helper.setBlock(new BlockPos(x, ColonyArena.GROUND, z), Blocks.SNOW);
        }
        var config = AulConfig.defaults();
        ModBootstrap bootstrap;
        if (file != null) {
            bootstrap = file.start();
        } else {
            bootstrap = new ModBootstrap(config, "1.0", "1.21.11", ignored -> new ServerSession(config));
            bootstrap.start(server);
        }
        var session = bootstrap.session(server).orElseThrow();
        var from = ColonyArena.village(helper, A_X, Z, RADIUS);
        var to = ColonyArena.village(helper, B_X, Z, RADIUS);
        session.villages().register(from);
        session.villages().register(to);
        ColonyArena.bed(helper, A_X - 3, Z - 3);
        ColonyArena.bed(helper, A_X, Z - 3);
        helper.setBlock(CHEST, Blocks.CHEST);
        var chestPos = helper.absolutePos(CHEST);
        helper.assertTrue(SettlementContainers.register(level, from, session.warehouses(), chestPos).outcome().success(), "Chest must be registered");
        var chest = (ChestBlockEntity) level.getBlockEntity(chestPos);
        if (shovel) chest.setItem(0, new ItemStack(Items.WOODEN_SHOVEL));
        var builder = ColonyArena.villager(helper, A_X + 2, Z, true);
        CitizenRoles.set(builder, Profession.BUILDER);
        CitizenRoles.setPinned(builder, true);
        return new World(bootstrap, session, from, to, builder, chest);
    }

    /** План развития первой деревни сразу: кроватей хватает, стройки нет — выбран сосед и начат поиск пути. */
    private static void evaluate(GameTestHelper helper, World world) {
        var server = helper.getLevel().getServer();
        var plan = world.bootstrap().development(server).orElseThrow().evaluate(server, world.session(),
                world.bootstrap().economy(server).orElseThrow(), world.from());
        helper.assertTrue(plan.decision() == net.aulcolonies.construction.HousingRule.Decision.ENOUGH_BEDS && plan.detail().startsWith("дорога"),
                "Road must be chosen by the plan: " + plan);
        helper.assertTrue(world.session().citizens().constructions().roads().pending(world.from().id()), "Road search started");
    }

    /** Лопата у строителя или на складе. */
    private static ItemStack shovel(World world) {
        for (var container : List.of(world.builder().getInventory(), world.chest())) {
            for (int slot = 0; slot < container.getContainerSize(); slot++) {
                var stack = container.getItem(slot);
                if (stack.is(Items.WOODEN_SHOVEL)) return stack;
            }
        }
        return ItemStack.EMPTY;
    }

    /** Тропа — одна связная по сторонам полоса от края первой деревни до территории второй. */
    private static void assertConnected(GameTestHelper helper, World world, Set<BlockPos> path) {
        var start = path.stream().filter(pos -> distance(world.from(), pos) >= RADIUS - 1.5 && distance(world.from(), pos) <= RADIUS + 1.5)
                .findFirst().orElse(null);
        helper.assertTrue(start != null, "Path must start at the edge of the first village");
        helper.assertTrue(path.stream().noneMatch(pos -> distance(world.from(), pos) < RADIUS - 1.5), "Path must not enter deep into the first village");
        var seen = new HashSet<BlockPos>();
        var queue = new ArrayDeque<BlockPos>();
        queue.add(start);
        seen.add(start);
        while (!queue.isEmpty()) {
            var pos = queue.poll();
            for (var next : List.of(pos.north(), pos.south(), pos.east(), pos.west())) {
                if (path.contains(next) && seen.add(next)) queue.add(next);
            }
        }
        helper.assertTrue(seen.size() == path.size(), "Path must be one strip: " + seen.size() + " of " + path.size());
        helper.assertTrue(path.stream().anyMatch(pos -> CitizenController.inside(world.to(), pos.getX(), pos.getZ())), "Path must reach the second village");
        // Связная полоса пересекает столбец посередине пруда — значит, обходит воду (по воде клеток нет).
        int pondMiddle = helper.absolutePos(new BlockPos((POND_X0 + POND_X1) / 2, 0, 0)).getX();
        helper.assertTrue(path.stream().anyMatch(pos -> pos.getX() == pondMiddle), "Path must go around the pond");
    }

    private static double distance(Village village, BlockPos pos) {
        double dx = village.center().x() - pos.getX(), dz = village.center().z() - pos.getZ();
        return Math.sqrt(dx * dx + dz * dz);
    }

    private static int count(GameTestHelper helper, net.minecraft.world.level.block.Block block) {
        int result = 0;
        for (var pos : BlockPos.betweenClosed(helper.absolutePos(new BlockPos(0, ColonyArena.FLOOR - 1, 0)),
                helper.absolutePos(new BlockPos(63, ColonyArena.GROUND + 2, 63)))) {
            if (helper.getLevel().getBlockState(pos).is(block)) result++;
        }
        return result;
    }

    private static Set<BlockPos> positions(GameTestHelper helper, net.minecraft.world.level.block.Block block, int y) {
        var result = new HashSet<BlockPos>();
        for (var pos : BlockPos.betweenClosed(helper.absolutePos(new BlockPos(0, y, 0)), helper.absolutePos(new BlockPos(63, y, 63)))) {
            if (helper.getLevel().getBlockState(pos).is(block)) result.add(pos.immutable());
        }
        return result;
    }
}
