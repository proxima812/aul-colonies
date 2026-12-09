package net.aulcolonies;

import net.aulcolonies.citizen.CitizenRoles;
import net.aulcolonies.citizen.Profession;
import net.aulcolonies.config.AulConfig;
import net.aulcolonies.core.ModBootstrap;
import net.aulcolonies.core.ModConstants;
import net.aulcolonies.core.ServerSession;
import net.aulcolonies.integration.fabric.CitizenController;
import net.aulcolonies.integration.fabric.SettlementContainers;
import net.aulcolonies.integration.fabric.VillageDevelopment;
import net.aulcolonies.integration.fabric.VillageBoard;
import net.aulcolonies.integration.fabric.VillageRoads;
import net.aulcolonies.village.VillageNames;
import net.aulcolonies.integration.fabric.ZoneBanners;
import net.aulcolonies.village.Village;
import net.aulcolonies.village.Zone;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.network.chat.Component;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BannerBlockEntity;
import net.minecraft.world.level.block.entity.ChestBlockEntity;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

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
    /** Ограды поперёк арены с ямой вместо прохода (сценарий засыпки). */
    private static final int FENCE_1 = 26, FENCE_2 = 38;
    private static final String NO_DIRT = "нет земли для засыпки ямы";
    /** Полуширина поля зрения проверки зоны знамени {@link Zone#RADIUS}. */
    private static final int ZONE = Zone.RADIUS;
    /** Знамя «Поле» посреди прямого пути; зона — квадрат {@code 2·ZONE+1} вокруг него. */
    private static final int BANNER_X = 32;
    /** Участки полосы препятствий (в относительных координатах арены). */
    private static final Box CLIFF = new Box(20, ColonyArena.FLOOR - 2, 29, 22, ColonyArena.GROUND + 1, 35);
    private static final Box HOUSE = new Box(25, ColonyArena.FLOOR, 29, 29, ColonyArena.GROUND + 3, 35);
    private static final Box FENCE = new Box(31, ColonyArena.FLOOR, 24, 31, ColonyArena.GROUND + 1, 40);
    private static final Box FIELD = new Box(33, ColonyArena.FLOOR - 1, 30, 37, ColonyArena.GROUND + 1, 34);

    private record Box(int x0, int y0, int z0, int x1, int y1, int z1) {}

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
        // Строка дороги в сводке у колокола на языке клиента: во время прокладки и после неё.
        var english = new CapturingPlayer(level, "Ann", "en_us");
        var russian = new CapturingPlayer(level, "Boris", "ru_ru");
        var buildingLines = new ArrayList<String>();
        for (int tick = 1; tick <= TICKS; tick++) {
            int now = tick;
            helper.runAtTickTime(tick, () -> ColonyArena.guard(helper, () -> {
                if (finished.get()) return;
                world.bootstrap().tick(server);
                if (now == 2) evaluate(helper, world);
                var status = roads.status(world.from().id()).orElse(null);
                if (buildingLines.isEmpty() && status != null && status.state() == VillageRoads.State.BUILDING && status.percent() > 0) {
                    buildingLines.addAll(summary(level, world, english));
                    buildingLines.addAll(summary(level, world, russian));
                }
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
            assertStrip(helper, world, path);
            assertAroundPond(helper, path);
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
            var name = VillageNames.village(world.to().id());
            var latin = VillageNames.latin(name);
            helper.assertTrue(buildingLines.stream().anyMatch(line -> line.startsWith("Road to \"" + latin + "\" — ") && line.endsWith("%"))
                            && buildingLines.stream().anyMatch(line -> line.startsWith("Дорога к «" + name + "» — ") && line.endsWith("%")),
                    "Summary road line while building: " + buildingLines);
            var doneLines = summary(level, world, english);
            doneLines.addAll(summary(level, world, russian));
            helper.assertTrue(doneLines.contains("Road to \"" + latin + "\" — done") && doneLines.contains("Дорога к «" + name + "» — готова"),
                    "Summary road line when done: " + doneLines);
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
                    // План запросов держит норму лопаты: по одной на строителя без лопаты, предмет — деревянная лопата.
                    var all = requests(helper, world).plan().requests().stream().map(resolution -> resolution.request()).toList();
                    var norm = all.stream().filter(request -> request.requester().equals("need:tools/shovel")).findFirst().orElse(null);
                    helper.assertTrue(norm != null && norm.count() == 1 && norm.item().key().equals("minecraft:wooden_shovel"),
                            "The request plan must hold the shovel norm: " + norm + " among " + all);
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
     * Две ограды поперёк арены, в каждой единственный проход — яма глубиной в блок (на пути ровно две ямы). Земли на складе
     * нет: строитель ждёт у первой ямы, план запросов держит норму {@code need:road/dirt}; когда землю положили в сундук
     * склада, ямы засыпаются ею — на месте каждой появляется тропа на уровне соседних клеток, а на складе остаётся земля за
     * вычетом числа ям.
     */
    @GameTest(structure = ColonyArena.COLONY, maxTicks = TICKS + 100, skyAccess = true)
    public void pitsWaitForWarehouseDirtAndAreFilledWithIt(GameTestHelper helper) {
        var world = world(helper, true, VillageRoadsGameTest::pitFences);
        var level = helper.getLevel();
        var server = level.getServer();
        var roads = world.session().citizens().constructions().roads();
        int stock = 10;
        var pits = List.of(new BlockPos(FENCE_1, ColonyArena.FLOOR, Z), new BlockPos(FENCE_2, ColonyArena.FLOOR, Z));
        int grassBefore = count(helper, Blocks.GRASS_BLOCK);
        int fencesBefore = count(helper, Blocks.OAK_FENCE);
        helper.assertTrue(pits.stream().allMatch(pit -> helper.getBlockState(pit).isAir()), "Both gaps start as one-block pits");
        var pausedAt = new AtomicInteger(-1);
        var doneAt = new AtomicInteger(-1);
        var finished = new AtomicBoolean();
        for (int tick = 1; tick <= TICKS; tick++) {
            int now = tick;
            helper.runAtTickTime(tick, () -> ColonyArena.guard(helper, () -> {
                if (finished.get()) return;
                world.bootstrap().tick(server);
                if (now == 2) evaluate(helper, world);
                var status = roads.status(world.from().id()).orElse(null);
                if (pausedAt.get() < 0 && status != null && NO_DIRT.equals(status.reason())) {
                    pausedAt.set(now);
                    int fence = helper.absolutePos(pits.getFirst()).getX();
                    helper.assertTrue(pits.stream().allMatch(pit -> helper.getBlockState(pit).isAir()), "Pits stay empty without dirt");
                    var before = positions(helper, Blocks.DIRT_PATH, ColonyArena.FLOOR);
                    helper.assertTrue(!before.isEmpty() && before.stream().allMatch(pos -> pos.getX() < fence), "The road is paved up to the first pit: " + before.size());
                    helper.assertTrue(!ColonyArena.contents(world.chest()).containsKey("minecraft:dirt"), "No dirt on the warehouse yet");
                    var all = requests(helper, world).plan().requests().stream().map(resolution -> resolution.request()).toList();
                    var norm = all.stream().filter(request -> request.requester().equals("need:road/dirt")).findFirst().orElse(null);
                    helper.assertTrue(norm != null && norm.count() == pits.size() && norm.item().key().equals("minecraft:dirt"),
                            "The request plan must hold the dirt norm for both pits: " + norm + " among " + all);
                    world.chest().setItem(1, new ItemStack(Items.DIRT, stock));
                }
                if (doneAt.get() < 0 && pausedAt.get() >= 0 && status == null && roads.done(level, world.from()).contains(world.to().id())) {
                    doneAt.set(now);
                }
            }));
        }
        helper.succeedWhen(() -> ColonyArena.checked(helper, () -> {
            helper.assertTrue(doneAt.get() >= 0, "Road not finished: paused " + pausedAt + ", status " + roads.status(world.from().id()) + ", paths "
                    + count(helper, Blocks.DIRT_PATH) + ", builder at " + world.builder().blockPosition() + " " + ColonyArena.contents(world.builder().getInventory())
                    + ", chest " + ColonyArena.contents(world.chest()));
            var path = positions(helper, Blocks.DIRT_PATH, ColonyArena.FLOOR);
            int cells = path.size();
            helper.assertTrue(cells > 0 && count(helper, Blocks.DIRT_PATH) == cells, "Path only on the top layer of the floor: " + cells);
            for (var pit : pits) {
                helper.assertTrue(helper.getBlockState(pit).is(Blocks.DIRT_PATH), "The pit is a path at the neighbours' level at " + pit);
                helper.assertTrue(helper.getBlockState(pit.below()).is(Blocks.STONE), "Pit bottom untouched at " + pit);
            }
            helper.assertTrue(count(helper, Blocks.DIRT) == 0, "No loose dirt blocks left: every filled block became a path");
            helper.assertTrue(count(helper, Blocks.GRASS_BLOCK) + cells - pits.size() == grassBefore, "Path cells are former grass, pits excepted");
            helper.assertTrue(count(helper, Blocks.OAK_FENCE) == fencesBefore, "Fences untouched");
            assertStrip(helper, world, path);
            // Земля: со склада ушло ровно по блоку на яму (остаток — в сундуке или у строителя), износ — по клетке.
            long dirt = ColonyArena.contents(world.chest()).getOrDefault("minecraft:dirt", 0L)
                    + ColonyArena.contents(world.builder().getInventory()).getOrDefault("minecraft:dirt", 0L)
                    + ColonyArena.dropped(helper).getOrDefault("minecraft:dirt", 0L);
            helper.assertTrue(dirt == stock - pits.size(), "Dirt: " + stock + " - " + pits.size() + " pits expected, found " + dirt);
            var shovel = shovel(world);
            helper.assertTrue(!shovel.isEmpty() && shovel.getDamageValue() == cells, "Wear must be one per cell, pits included: " + cells + ", got "
                    + (shovel.isEmpty() ? "no shovel" : shovel.getDamageValue()));
            finished.set(true);
            ModConstants.LOGGER.info("[AUL Colonies test] Road with pits: paused at tick {}, done at tick {}, {} cells, shovel damage {}, dirt left {}",
                    pausedAt.get(), doneAt.get(), cells, shovel.getDamageValue(), dirt);
            world.bootstrap().stop(server);
            ColonyArena.release(helper);
        }));
    }

    /**
     * Полоса препятствий поперёк прямого пути: обрыв в два блока, закрытый дом, поле на пашне с водой и забор. Дорога идёт
     * в обход, и ни один блок препятствий не меняется; полоса тропы — одна связная от края первой деревни до второй.
     */
    @GameTest(structure = ColonyArena.COLONY, maxTicks = TICKS + 100, skyAccess = true)
    public void roadGoesAroundCliffHouseFieldAndFence(GameTestHelper helper) {
        var world = world(helper, true, VillageRoadsGameTest::obstacleCourse);
        var level = helper.getLevel();
        var server = level.getServer();
        var roads = world.session().citizens().constructions().roads();
        var boxes = Map.of("cliff", CLIFF, "house", HOUSE, "fence", FENCE, "field", FIELD);
        var before = new HashMap<String, Map<BlockPos, Block>>();
        boxes.forEach((name, box) -> before.put(name, blocks(helper, box)));
        helper.assertTrue(before.get("field").containsValue(Blocks.FARMLAND) && before.get("cliff").containsValue(Blocks.AIR),
                "The course is built: farmland and a hole");
        int grassBefore = count(helper, Blocks.GRASS_BLOCK);
        var doneAt = new AtomicInteger(-1);
        var finished = new AtomicBoolean();
        for (int tick = 1; tick <= TICKS; tick++) {
            int now = tick;
            helper.runAtTickTime(tick, () -> ColonyArena.guard(helper, () -> {
                if (finished.get()) return;
                world.bootstrap().tick(server);
                if (now == 2) evaluate(helper, world);
                if (doneAt.get() < 0 && roads.status(world.from().id()).isEmpty() && roads.done(level, world.from()).contains(world.to().id())) doneAt.set(now);
            }));
        }
        helper.succeedWhen(() -> ColonyArena.checked(helper, () -> {
            helper.assertTrue(doneAt.get() >= 0, "Road not finished: status " + roads.status(world.from().id()) + ", paths " + count(helper, Blocks.DIRT_PATH)
                    + ", builder at " + world.builder().blockPosition());
            var path = positions(helper, Blocks.DIRT_PATH, ColonyArena.FLOOR);
            int cells = path.size();
            helper.assertTrue(cells > 0 && count(helper, Blocks.DIRT_PATH) == cells, "Path only on the top layer of the floor: " + cells);
            // Прямой путь — 29 клеток; обход пяти препятствий заметно длиннее.
            helper.assertTrue(cells > 36, "The road must bypass the obstacles: only " + cells + " cells");
            boxes.forEach((name, box) -> assertUntouched(helper, name, before.get(name), box));
            helper.assertTrue(count(helper, Blocks.GRASS_BLOCK) + cells == grassBefore, "Path is former grass, nothing placed");
            assertStrip(helper, world, path);
            var shovel = shovel(world);
            helper.assertTrue(!shovel.isEmpty() && shovel.getDamageValue() == cells, "Wear must equal " + cells + " cells");
            finished.set(true);
            ModConstants.LOGGER.info("[AUL Colonies test] Road around obstacles: done at tick {}, {} cells", doneAt.get(), cells);
            world.bootstrap().stop(server);
            ColonyArena.release(helper);
        }));
    }

    /**
     * Знамя «Поле» посреди прямого пути: зона знамени (17×17) целиком закрыта — дорога идёт в обход, внутри зоны ни одной
     * тропы и ни одного изменённого блока, знамя на месте и распознано.
     */
    @GameTest(structure = ColonyArena.COLONY, maxTicks = TICKS + 100, skyAccess = true)
    public void roadGoesAroundAFieldBannerZone(GameTestHelper helper) {
        var world = world(helper, true, VillageRoadsGameTest::fieldBanner);
        var level = helper.getLevel();
        var server = level.getServer();
        var roads = world.session().citizens().constructions().roads();
        var banner = helper.absolutePos(new BlockPos(BANNER_X, ColonyArena.GROUND, Z));
        var zone = new Box(BANNER_X - ZONE, ColonyArena.FLOOR - 1, Z - ZONE, BANNER_X + ZONE, ColonyArena.GROUND + 1, Z + ZONE);
        var before = blocks(helper, zone);
        helper.assertTrue(ZoneBanners.scan(level, banner.getX() - 1, banner.getZ() - 1, banner.getX() + 1, banner.getZ() + 1).size() == 1,
                "The named banner is recognized as a zone");
        int grassBefore = count(helper, Blocks.GRASS_BLOCK);
        var doneAt = new AtomicInteger(-1);
        var finished = new AtomicBoolean();
        for (int tick = 1; tick <= TICKS; tick++) {
            int now = tick;
            helper.runAtTickTime(tick, () -> ColonyArena.guard(helper, () -> {
                if (finished.get()) return;
                world.bootstrap().tick(server);
                if (now == 2) evaluate(helper, world);
                if (doneAt.get() < 0 && roads.status(world.from().id()).isEmpty() && roads.done(level, world.from()).contains(world.to().id())) doneAt.set(now);
            }));
        }
        helper.succeedWhen(() -> ColonyArena.checked(helper, () -> {
            helper.assertTrue(doneAt.get() >= 0, "Road not finished: status " + roads.status(world.from().id()) + ", paths " + count(helper, Blocks.DIRT_PATH)
                    + ", builder at " + world.builder().blockPosition());
            var path = positions(helper, Blocks.DIRT_PATH, ColonyArena.FLOOR);
            int cells = path.size();
            helper.assertTrue(cells > 36, "The road must bypass the zone: only " + cells + " cells");
            helper.assertTrue(path.stream().noneMatch(pos -> inZone(banner, pos)), "No path cell inside the field zone");
            assertUntouched(helper, "zone", before, zone);
            helper.assertTrue(count(helper, Blocks.GRASS_BLOCK) + cells == grassBefore, "Path is former grass, nothing placed");
            assertStrip(helper, world, path);
            finished.set(true);
            ModConstants.LOGGER.info("[AUL Colonies test] Road around the field zone: done at tick {}, {} cells", doneAt.get(), cells);
            world.bootstrap().stop(server);
            ColonyArena.release(helper);
        }));
    }

    /**
     * Ремонт готовой дороги (интервал проверки сокращён до {@link #REPAIR}): клетки, ставшие травой и землёй, снова тропа
     * с износом лопаты по единице. Не тронуты клетка с камнем игрока, клетка с постройкой над ней и все клетки в зоне
     * знамени «Поле», поставленного после дороги; путь не перестраивается, метка одна, до срока проверки ремонта нет.
     */
    @GameTest(structure = ColonyArena.COLONY, maxTicks = 4100, skyAccess = true)
    public void repairRestoresBrokenCellsAndSkipsPlayerBuilds(GameTestHelper helper) {
        // Без квот ролей: нет стражника, тёмных мест для факелов и спроса на мастерскую с печами, который отложил бы ремонт.
        var world = world(helper, true, ignored -> {}, ColonyArena.noQuotas());
        var level = helper.getLevel();
        var server = level.getServer();
        var roads = world.session().citizens().constructions().roads();
        roads.setRepairInterval(REPAIR);
        var plannedAt = new AtomicInteger(-1);
        var doneAt = new AtomicInteger(-1);
        var startedAt = new AtomicInteger(-1);
        var repairedAt = new AtomicInteger(-1);
        var endAt = new AtomicInteger(-1);
        var damage = new Damage();
        var finished = new AtomicBoolean();
        // Диагностика редкого сбоя общего прогона (дорога достроена только к тику ~3600): что было со строителем, пока дорога стояла.
        var stalls = new ArrayList<String>();
        for (int tick = 1; tick <= 3900; tick++) {
            int now = tick;
            helper.runAtTickTime(tick, () -> ColonyArena.guard(helper, () -> {
                if (finished.get()) return;
                world.bootstrap().tick(server);
                if (now == 2) evaluate(helper, world);
                var status = roads.status(world.from().id()).orElse(null);
                if (plannedAt.get() < 0 && status != null && status.state() == VillageRoads.State.BUILDING) plannedAt.set(now);
                if (doneAt.get() < 0) {
                    if (now >= 600 && now % 300 == 0 && stalls.size() < 12) {
                        stalls.add(now + ": day " + level.getDayTime() % 24000 + ", " + world.session().citizens().jobStage(world.builder().getUUID()).orElse("none")
                                + ", " + (status == null ? "-" : status.state() + " " + status.percent() + "% " + status.reason()) + ", at "
                                + helper.relativePos(world.builder().blockPosition()) + (world.builder().isSleeping() ? ", sleeping" : ""));
                    }
                    if (plannedAt.get() >= 0 && status == null && roads.done(level, world.from()).contains(world.to().id())) {
                        doneAt.set(now);
                        damage.apply(helper, world);
                    }
                    return;
                }
                int since = now - doneAt.get();
                if (startedAt.get() < 0) {
                    if (since == REPAIR / 2) {
                        develop(helper, world);
                        helper.assertTrue(roads.status(world.from().id()).isEmpty(), "No check before the interval: " + roads.status(world.from().id()));
                    }
                    if (since == REPAIR) {
                        develop(helper, world);
                        var check = roads.status(world.from().id()).orElse(null);
                        helper.assertTrue(check != null && check.repair() && check.state() == VillageRoads.State.BUILDING && check.target().equals(world.to().id()),
                                "A repair check must start at the interval: " + check);
                        startedAt.set(now);
                    }
                    return;
                }
                if (repairedAt.get() < 0) {
                    if (status == null) repairedAt.set(now);
                    return;
                }
                int after = now - repairedAt.get();
                if (after == 1 || after == REPAIR / 2) {
                    develop(helper, world);
                    helper.assertTrue(roads.status(world.from().id()).isEmpty() && !roads.pending(world.from().id()),
                            "The next check is not earlier than the interval after the repair: " + roads.status(world.from().id()));
                }
                if (after == REPAIR / 2 + 1) endAt.set(now);
            }));
        }
        helper.succeedWhen(() -> ColonyArena.checked(helper, () -> {
            helper.assertTrue(endAt.get() >= 0, "Repair not finished: done " + doneAt + ", started " + startedAt + ", repaired " + repairedAt + ", status "
                    + roads.status(world.from().id()) + ", builder at " + world.builder().blockPosition() + ", day time " + helper.getLevel().getDayTime() % 24000
                    + ", sleeping " + world.builder().isSleeping() + ", stage " + world.session().citizens().jobStage(world.builder().getUUID()).orElse("none")
                    + ", tags " + world.builder().getTags() + ", stalls " + stalls);
            var path = positions(helper, Blocks.DIRT_PATH, ColonyArena.FLOOR);
            var expected = new HashSet<>(damage.original);
            expected.removeAll(damage.zone);
            expected.remove(damage.stone);
            expected.remove(damage.covered);
            helper.assertTrue(path.equals(expected), "Only the cells outside the zone and the player builds are paths again: " + path.size() + " of "
                    + expected.size() + " expected; missing " + diff(expected, path) + ", extra " + diff(path, expected) + ", zone " + damage.zone.size()
                    + " cells, extras in zone " + path.stream().filter(pos -> !expected.contains(pos) && damage.zone.contains(pos)).count()
                    + ", banner " + damage.banner + ", zones now " + ZoneBanners.scan(level, damage.banner.getX() - 1, damage.banner.getZ() - 1,
                    damage.banner.getX() + 1, damage.banner.getZ() + 1));
            for (var pos : List.of(damage.grass, damage.dirt)) {
                helper.assertTrue(level.getBlockState(pos).is(Blocks.DIRT_PATH), "Broken cell restored at " + pos);
            }
            helper.assertTrue(level.getBlockState(damage.stone).is(Blocks.STONE), "The player's stone stays at " + damage.stone);
            helper.assertTrue(level.getBlockState(damage.covered).is(Blocks.DIRT) && level.getBlockState(damage.covered.above()).is(Blocks.STONE_BRICKS),
                    "A cell under the player's wall is skipped at " + damage.covered + ": " + level.getBlockState(damage.covered) + " under "
                    + level.getBlockState(damage.covered.above()));
            helper.assertTrue(!damage.zone.isEmpty() && damage.zone.stream().allMatch(pos -> level.getBlockState(pos).is(Blocks.GRASS_BLOCK)),
                    "The banner zone cells stay grass: " + damage.zone.size());
            var shovel = shovel(world);
            helper.assertTrue(!shovel.isEmpty() && shovel.getDamageValue() == damage.wear + 2, "Wear grows by the two restored cells: " + damage.wear + " → "
                    + (shovel.isEmpty() ? "no shovel" : shovel.getDamageValue()));
            var markers = level.getEntities(EntityType.MARKER, helper.getBounds(), marker -> marker.getTags().contains("aul_colonies.road"));
            helper.assertTrue(markers.size() == 1 && markers.getFirst().getTags().contains("aul_colonies.road.done"),
                    "One finished marker, no second one: " + markers.stream().map(marker -> marker.getTags()).toList());
            finished.set(true);
            ModConstants.LOGGER.info("[AUL Colonies test] Road repair: done at tick {}, check started {} ticks later, repaired at tick {}, {} cells, {} in the zone,"
                    + " shovel damage {} → {}", doneAt.get(), startedAt.get() - doneAt.get(), repairedAt.get(), damage.original.size(), damage.zone.size(),
                    damage.wear, shovel.getDamageValue());
            world.bootstrap().stop(server);
            ColonyArena.release(helper);
        }));
    }

    /** Срок проверки готовой дороги в тестах ремонта вместо 72 000 тиков. */
    private static final int REPAIR = 600;

    /** Повреждения готовой дороги: что сломано, что поставил игрок, что закрыла зона знамени. */
    private static final class Damage {
        Set<BlockPos> original = Set.of();
        final Set<BlockPos> zone = new HashSet<>();
        BlockPos grass, dirt, stone, covered, banner;
        int wear;

        void apply(GameTestHelper helper, World world) {
            var level = helper.getLevel();
            original = positions(helper, Blocks.DIRT_PATH, ColonyArena.FLOOR);
            var sorted = new ArrayList<>(original);
            sorted.sort(Comparator.<BlockPos>comparingInt(BlockPos::getX).thenComparingInt(BlockPos::getZ));
            // Знамя рядом с последней клеткой (у второй деревни): зона накрывает конец дороги, начало остаётся свободным.
            var last = sorted.getLast();
            var banner = last.above();
            for (int dz = 2; original.contains(banner.below()) || original.contains(banner); dz++) banner = last.above().south(dz);
            level.setBlockAndUpdate(banner, Blocks.WHITE_BANNER.defaultBlockState());
            var entity = (BannerBlockEntity) level.getBlockEntity(banner);
            helper.assertTrue(entity != null, "The banner has a block entity");
            var named = new ItemStack(Items.WHITE_BANNER);
            named.set(DataComponents.CUSTOM_NAME, Component.literal("Поле"));
            entity.applyComponentsFromItemStack(named);
            var center = banner;
            this.banner = banner;
            var zones = ZoneBanners.scan(level, center.getX() - 1, center.getZ() - 1, center.getX() + 1, center.getZ() + 1);
            helper.assertTrue(zones.size() == 1 && zones.getFirst().x() == center.getX() && zones.getFirst().z() == center.getZ(),
                    "The banner is a zone at " + center + ": " + zones);
            sorted.stream().filter(pos -> inZone(center, pos)).forEach(zone::add);
            var free = sorted.stream().filter(pos -> !zone.contains(pos)).toList();
            helper.assertTrue(free.size() >= 8 && !zone.isEmpty(), "The road has cells outside and inside the zone: " + free.size() + " / " + zone.size());
            grass = free.get(1);
            dirt = free.get(free.size() / 3);
            stone = free.get(free.size() / 2);
            covered = free.get(free.size() * 2 / 3);
            wear = shovel(world).getDamageValue();
            level.setBlockAndUpdate(grass, Blocks.GRASS_BLOCK.defaultBlockState());
            level.setBlockAndUpdate(dirt, Blocks.DIRT.defaultBlockState());
            level.setBlockAndUpdate(stone, Blocks.STONE.defaultBlockState());
            // Земля, а не трава: трава под блоком игрока сама стала бы землёй от случайного тика, и проверка гуляла бы.
            level.setBlockAndUpdate(covered, Blocks.DIRT.defaultBlockState());
            level.setBlockAndUpdate(covered.above(), Blocks.STONE_BRICKS.defaultBlockState());
            for (var pos : zone) level.setBlockAndUpdate(pos, Blocks.GRASS_BLOCK.defaultBlockState());
        }
    }

    private static List<BlockPos> diff(Set<BlockPos> from, Set<BlockPos> other) {
        return from.stream().filter(pos -> !other.contains(pos)).sorted().limit(6).toList();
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
            // Строитель на дороге вне территории: новая сессия подхватывает его обходом работников вне территории (раз в 400 тиков);
            // запас до 900 тиков на дорогу к клетке (в общем прогоне бывало 703), прежний простой без обхода — 1618.
            helper.assertTrue(resumedAt.get() - restartedAt.get() <= 900, "The builder off the territory resumes soon after the restart: next cell at tick "
                    + resumedAt + ", restart at tick " + restartedAt);
            var path = positions(helper, Blocks.DIRT_PATH, ColonyArena.FLOOR);
            int cells = path.size();
            helper.assertTrue(count(helper, Blocks.GRASS_BLOCK) + cells == grassBefore, "Path is the same grass");
            assertStrip(helper, world, path);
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
        return world(helper, shovel, VillageRoadsGameTest::pondAndSnow);
    }

    private static void pondAndSnow(GameTestHelper helper) {
        for (int x = POND_X0; x <= POND_X1; x++) for (int z = POND_Z0; z <= POND_Z1; z++) {
            helper.setBlock(new BlockPos(x, ColonyArena.FLOOR, z), Blocks.WATER);
        }
        for (int x = SNOW_X0; x <= SNOW_X1; x++) for (int z = 1; z < 63; z++) {
            helper.setBlock(new BlockPos(x, ColonyArena.GROUND, z), Blocks.SNOW);
        }
    }

    /** Две ограды из края в край с ямой в блок вместо прохода на линии деревень. */
    private static void pitFences(GameTestHelper helper) {
        for (int x : new int[] {FENCE_1, FENCE_2}) {
            for (int z = 1; z < 63; z++) helper.setBlock(new BlockPos(x, ColonyArena.GROUND, z), Blocks.OAK_FENCE);
            helper.setBlock(new BlockPos(x, ColonyArena.GROUND, Z), Blocks.AIR);
            helper.setBlock(new BlockPos(x, ColonyArena.FLOOR, Z), Blocks.AIR);
        }
    }

    /** Обрыв в два блока, дом без входа, поле с водой посередине и забор — все на прямой между деревнями. */
    private static void obstacleCourse(GameTestHelper helper) {
        for (int x = CLIFF.x0(); x <= CLIFF.x1(); x++) for (int z = CLIFF.z0(); z <= CLIFF.z1(); z++) {
            helper.setBlock(new BlockPos(x, ColonyArena.FLOOR, z), Blocks.AIR);
            helper.setBlock(new BlockPos(x, ColonyArena.FLOOR - 1, z), Blocks.AIR);
            helper.setBlock(new BlockPos(x, ColonyArena.FLOOR - 2, z), Blocks.STONE);
        }
        for (int x = HOUSE.x0(); x <= HOUSE.x1(); x++) for (int z = HOUSE.z0(); z <= HOUSE.z1(); z++) {
            boolean wall = x == HOUSE.x0() || x == HOUSE.x1() || z == HOUSE.z0() || z == HOUSE.z1();
            // Пол дома — не трава: трава под крышей сама становится землёй, и «тронутой» её посчитала бы проверка.
            helper.setBlock(new BlockPos(x, ColonyArena.FLOOR, z), Blocks.COBBLESTONE);
            for (int dy = 0; dy < 3; dy++) helper.setBlock(new BlockPos(x, ColonyArena.GROUND + dy, z), wall ? Blocks.STONE_BRICKS : Blocks.AIR);
            helper.setBlock(new BlockPos(x, ColonyArena.GROUND + 3, z), Blocks.STONE_BRICKS);
        }
        for (int z = FENCE.z0(); z <= FENCE.z1(); z++) helper.setBlock(new BlockPos(FENCE.x0(), ColonyArena.GROUND, z), Blocks.OAK_FENCE);
        for (int x = FIELD.x0(); x <= FIELD.x1(); x++) for (int z = FIELD.z0(); z <= FIELD.z1(); z++) {
            helper.setBlock(new BlockPos(x, ColonyArena.FLOOR, z), Blocks.FARMLAND);
        }
        // Вода в середине поля: пашня остаётся увлажнённой и не превращается в землю от случайных тиков.
        helper.setBlock(new BlockPos((FIELD.x0() + FIELD.x1()) / 2, ColonyArena.FLOOR, (FIELD.z0() + FIELD.z1()) / 2), Blocks.WATER);
    }

    /** Знамя «Поле» на прямой между деревнями. */
    private static void fieldBanner(GameTestHelper helper) {
        var pos = new BlockPos(BANNER_X, ColonyArena.GROUND, Z);
        helper.setBlock(pos, Blocks.WHITE_BANNER);
        var banner = (BannerBlockEntity) helper.getLevel().getBlockEntity(helper.absolutePos(pos));
        helper.assertTrue(banner != null, "The banner has a block entity");
        var named = new ItemStack(Items.WHITE_BANNER);
        named.set(DataComponents.CUSTOM_NAME, Component.literal("Поле"));
        banner.applyComponentsFromItemStack(named);
    }

    private static boolean inZone(BlockPos banner, BlockPos pos) {
        return Math.abs(pos.getX() - banner.getX()) <= ZONE && Math.abs(pos.getZ() - banner.getZ()) <= ZONE;
    }

    private static Map<BlockPos, Block> blocks(GameTestHelper helper, Box box) {
        var result = new HashMap<BlockPos, Block>();
        for (var pos : BlockPos.betweenClosed(helper.absolutePos(new BlockPos(box.x0(), box.y0(), box.z0())),
                helper.absolutePos(new BlockPos(box.x1(), box.y1(), box.z1())))) {
            result.put(pos.immutable(), helper.getLevel().getBlockState(pos).getBlock());
        }
        return result;
    }

    /** Тип блока в каждой клетке участка прежний (состояние, например влажность пашни, может меняться). */
    private static void assertUntouched(GameTestHelper helper, String name, Map<BlockPos, Block> before, Box box) {
        var after = blocks(helper, box);
        for (var entry : before.entrySet()) {
            helper.assertTrue(after.get(entry.getKey()) == entry.getValue(), "The " + name + " was touched at " + entry.getKey() + ": "
                    + entry.getValue() + " → " + after.get(entry.getKey()));
        }
    }

    private static VillageDevelopment.Plan develop(GameTestHelper helper, World world) {
        var server = helper.getLevel().getServer();
        return world.bootstrap().development(server).orElseThrow().evaluate(server, world.session(), world.bootstrap().economy(server).orElseThrow(), world.from());
    }

    private static net.aulcolonies.integration.fabric.VillageRequests.Snapshot requests(GameTestHelper helper, World world) {
        var server = helper.getLevel().getServer();
        var economy = world.bootstrap().economy(server).orElseThrow();
        return economy.requests().evaluate(server, world.session(), economy, world.from()).orElseThrow();
    }

    private static World world(GameTestHelper helper, boolean shovel, Consumer<GameTestHelper> terrain) {
        return world(helper, shovel, terrain, AulConfig.defaults());
    }

    private static World world(GameTestHelper helper, boolean shovel, Consumer<GameTestHelper> terrain, AulConfig config) {
        return world(helper, shovel, terrain, config, null);
    }

    /** Пруд и снег; сессия поверх изолированного файла сохранений (сценарий рестарта). */
    private static World world(GameTestHelper helper, boolean shovel, SessionFile file) {
        return world(helper, shovel, VillageRoadsGameTest::pondAndSnow, AulConfig.defaults(), file);
    }

    /** {@code file != null} — сессия поверх изолированного файла сохранений (сценарий рестарта). */
    private static World world(GameTestHelper helper, boolean shovel, Consumer<GameTestHelper> terrain, AulConfig config, SessionFile file) {
        var level = helper.getLevel();
        var server = level.getServer();
        ColonyArena.daylight(helper, TICKS);
        ColonyArena.floor(helper, 64, 64, Blocks.GRASS_BLOCK);
        terrain.accept(helper);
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
        // Житель сразу свой: обход сессии соседнего сценария иначе мог присвоить его своей деревне первым.
        CitizenRoles.setHome(builder, from.id());
        // ИИ — после первого обхода жителей (тик 40): территория радиусом 6, и в общем прогоне строитель однажды ушёл с неё раньше
        // и работником не стал (найден в полусотне блоков от арены). Работник, раз начав работу, остаётся в учёте.
        builder.setNoAi(true);
        helper.runAtTickTime(41, () -> builder.setNoAi(false));
        return new World(bootstrap, session, from, to, builder, chest);
    }

    private static List<String> summary(net.minecraft.server.level.ServerLevel level, World world, CapturingPlayer viewer) {
        return new ArrayList<>(VillageBoard.lines(level, world.bootstrap(), world.session(), world.from(), viewer).stream()
                .map(net.minecraft.network.chat.Component::getString).toList());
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
    private static void assertStrip(GameTestHelper helper, World world, Set<BlockPos> path) {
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
    }

    /** Связная полоса пересекает столбец посередине пруда — значит, обходит воду (по воде клеток нет). */
    private static void assertAroundPond(GameTestHelper helper, Set<BlockPos> path) {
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
