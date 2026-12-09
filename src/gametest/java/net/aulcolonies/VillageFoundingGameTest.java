package net.aulcolonies;

import com.mojang.authlib.GameProfile;
import net.aulcolonies.citizen.CitizenRoles;
import net.aulcolonies.citizen.Profession;
import net.aulcolonies.config.AulConfig;
import net.aulcolonies.core.ModBootstrap;
import net.aulcolonies.core.ModConstants;
import net.aulcolonies.core.ServerSession;
import net.aulcolonies.integration.fabric.CitizenController;
import net.aulcolonies.integration.fabric.SettlementContainers;
import net.aulcolonies.integration.fabric.VillageDevelopment;
import net.aulcolonies.integration.fabric.VillageFounding;
import net.aulcolonies.integration.fabric.VillageGovernance;
import net.aulcolonies.integration.fabric.VillageMigration;
import net.aulcolonies.village.Village;
import net.aulcolonies.village.VillageState;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ClientInformation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.CommonListenerCookie;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.phys.AABB;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Основание дочерней деревни P11 ({@link VillageFounding}, переселенец {@code SettlerWork}) без команд: проверка основания
 * на 2000-м тике (треть интервала 6000), переселенец берёт сундук со склада под резервом, несёт его к центру нового
 * поселения, ставит и регистрирует складом; спутники идут следом через переселение R9.
 *
 * <p>Сценарии на арене {@code founding_arena} (104 блока) ищут место в 48 блоках ({@link VillageFounding#create}), а не
 * в 176–208: 48 — ближайшее расстояние, при котором центр нового поселения не ближе 32 блоков к краю территории родителя
 * (радиус 12). Сценарий {@link #foundingAtTheRealDistanceOf176BlocksWithAPlayerBetween} проверяет настоящие расстояния
 * игры на программно построенном плато в стороне от сетки тестов. Остальное — настоящие интервалы и проверки. Квоты ролей
 * нулевые, чтобы свободные жители не получили роль до основания; 9 из 12 жителей закреплены, у всех нет ИИ до основания:
 * жители с ИИ разбрелись бы с территории за 2000 тиков. После основания ИИ включается переселенцу и спутникам. Каждый
 * сценарий — в своём тестовом окружении (утро, отдельный пакет): спутники с тегом переселения не встречаются с
 * переселением других сценариев.
 */
public final class VillageFoundingGameTest {
    private static final int TICKS = 4800;
    private static final int RADIUS = 12;
    private static final int DISTANCE = 48;
    private static final int PARENT_X = 16;
    private static final int PARENT_Z = 32;
    /** Стена поперёк арены между родителем и местом основания (сценарий отмены). */
    private static final int WALL_X = 38;
    /** Два игровых дня на основание ({@code SettlerWork.GIVE_UP_TICKS}) от регистрации поселения на 2000-м тике и запас на возврат сундука. */
    private static final int GIVE_UP_TICKS = 48000;
    private static final int ABANDON_TICKS = VillageFounding.CHECK_TICKS / 3 + GIVE_UP_TICKS + 3000;
    /** Плато сценария настоящего расстояния: относительная Z северного края — в стороне от сетки тестов (она растёт в +X и +Z). */
    private static final int FAR_Z0 = -320;
    private static final int FAR_SIZE_X = 240;
    private static final int FAR_SIZE_Z = 64;
    private static final int FAR_PARENT_X = 24;
    /** Расстояния основания в игре ({@code VillageFounding.DISTANCES}). */
    private static final int[] GAME_DISTANCES = {176, 192, 208};
    private static final int FAR_TICKS = 7000;

    /** Родитель уровня «село» без свободных кроватей и с сундуком на складе. */
    private record Parent(Village village, ChestBlockEntity chest, List<Villager> villagers) {}

    @GameTest(structure = ColonyArena.FOUNDING, environment = "aul_colonies_test:founding", maxTicks = TICKS + 100, skyAccess = true)
    public void largeVillageFoundsADaughterSettlementWithItsOwnChest(GameTestHelper helper) {
        var level = helper.getLevel();
        var server = level.getServer();
        ColonyArena.floor(helper, 104, 64, Blocks.STONE);
        var config = ColonyArena.noQuotas();
        var bootstrap = new ModBootstrap(config, "1.0", "1.21.11", ignored -> new ServerSession(config));
        bootstrap.start(server);
        var session = bootstrap.session(server).orElseThrow();
        var home = parent(helper, session, PARENT_X, PARENT_Z);
        var parent = home.village();
        var parentChest = home.chest();
        var villagers = home.villagers();
        var founding = VillageFounding.create(bootstrap, DISTANCE);
        var migration = VillageMigration.create(bootstrap);

        var child = new AtomicReference<Village>();
        var settler = new AtomicReference<Villager>();
        var companions = new ArrayList<Villager>();
        var arrived = new java.util.HashSet<Villager>();
        var foundedAt = new AtomicInteger(-1);
        var tookAt = new AtomicInteger(-1);
        var placedAt = new AtomicInteger(-1);
        var arrivedAt = new AtomicInteger(-1);
        var finished = new AtomicBoolean();
        for (int tick = 1; tick <= TICKS; tick++) {
            int now = tick;
            helper.runAtTickTime(tick, () -> ColonyArena.guard(helper, () -> {
                if (finished.get()) return;
                bootstrap.tick(server);
                founding.tick(server);
                migration.tick(server);
                if (now == 1) assertReady(helper, bootstrap, session, parent);
                if (child.get() == null) {
                    var site = helper.absolutePos(new BlockPos(PARENT_X + DISTANCE, ColonyArena.GROUND, PARENT_Z));
                    founded(helper, session, home, site, now, child, settler, companions);
                    if (child.get() != null) foundedAt.set(now);
                    return;
                }
                var target = child.get();
                var carrier = settler.get();
                if (tookAt.get() < 0 && carrier.getInventory().countItem(Items.CHEST) == 1) {
                    tookAt.set(now);
                    helper.assertTrue(ColonyArena.contents(parentChest).getOrDefault("minecraft:chest", 0L) == 0, "Chest left the storage");
                }
                if (placedAt.get() < 0 && !session.warehouses().containers().forVillage(target.id().value()).isEmpty()) placedAt.set(now);
                if (arrive(helper, target, companions, arrived) && arrivedAt.get() < 0) arrivedAt.set(now);
            }));
        }
        helper.succeedWhen(() -> ColonyArena.checked(helper, () -> {
            var target = child.get();
            var carrier = settler.get();
            helper.assertTrue(target != null && placedAt.get() >= 0 && arrivedAt.get() >= 0, "Founding not finished: founded " + foundedAt
                    + ", chest taken " + tookAt + ", placed " + placedAt + ", companions arrived " + arrivedAt + describe(carrier, companions));
            var placed = assertSettled(helper, bootstrap, session, home, target, carrier, companions, helper.absolutePos(new BlockPos(1, ColonyArena.GROUND, 1)),
                    helper.absolutePos(new BlockPos(102, ColonyArena.GROUND, 62)));
            finished.set(true);
            ModConstants.LOGGER.info("[AUL Colonies test] P11 founding: settlement {} at tick {}, settler {} took the chest at tick {},"
                            + " storage at {} on tick {}, {} companions arrived at tick {}", target.id().value(), foundedAt.get(),
                    carrier.getUUID(), tookAt.get(), placed, placedAt.get(), companions.size(), arrivedAt.get());
            bootstrap.stop(server);
            ColonyArena.release(helper);
        }));
    }

    /**
     * Рестарт посреди основания. Переселенец взял сундук и вышел с территории родителя, спутники с тегом переселения ещё не
     * подхвачены переселением; сессия мода перезапускается через изолированный файл сохранений, экземпляры основания и
     * переселения создаются заново. Проверки: запись нового поселения пережила файл (P11, п. 7); новая сессия по тегу
     * {@code aul_colonies.settle.*} подхватывает переселенца с сундуком в инвентаре на обходе основания (раз в 400 тиков),
     * и он ставит сундук складом нового поселения; спутников подхватывает переселение (первая проверка, 600 тиков) и доводит
     * до места; второго основания нет. Пока сессия «выключена» — от рестарта до обхода нового экземпляра — у переселенца и
     * спутников нет ИИ: сценарий не зависит от случайной прогулки.
     */
    @GameTest(structure = ColonyArena.FOUNDING, environment = "aul_colonies_test:founding_restart", maxTicks = TICKS + 100, skyAccess = true)
    public void settlerPlacesTheCarriedChestAfterARestart(GameTestHelper helper) {
        var level = helper.getLevel();
        var server = level.getServer();
        ColonyArena.floor(helper, 104, 64, Blocks.STONE);
        var file = SessionFile.create(helper, ColonyArena.noQuotas(), "founding-restart");
        var bootstrap = new AtomicReference<>(file.start());
        var home = parent(helper, bootstrap.get().session(server).orElseThrow(), PARENT_X, PARENT_Z);
        var parent = home.village();
        var founding = new AtomicReference<>(VillageFounding.create(bootstrap.get(), DISTANCE));
        var migration = new AtomicReference<>(VillageMigration.create(bootstrap.get()));

        var child = new AtomicReference<Village>();
        var settler = new AtomicReference<Villager>();
        var companions = new ArrayList<Villager>();
        var arrived = new java.util.HashSet<Villager>();
        var foundedAt = new AtomicInteger(-1);
        var tookAt = new AtomicInteger(-1);
        var restartedAt = new AtomicInteger(-1);
        var placedAt = new AtomicInteger(-1);
        var arrivedAt = new AtomicInteger(-1);
        var finished = new AtomicBoolean();
        for (int tick = 1; tick <= TICKS; tick++) {
            int now = tick;
            helper.runAtTickTime(tick, () -> ColonyArena.guard(helper, () -> {
                if (finished.get()) return;
                bootstrap.get().tick(server);
                founding.get().tick(server);
                migration.get().tick(server);
                var session = bootstrap.get().session(server).orElseThrow();
                if (now == 1) assertReady(helper, bootstrap.get(), session, parent);
                if (child.get() == null) {
                    var site = helper.absolutePos(new BlockPos(PARENT_X + DISTANCE, ColonyArena.GROUND, PARENT_Z));
                    founded(helper, session, home, site, now, child, settler, companions);
                    if (child.get() != null) foundedAt.set(now);
                    return;
                }
                var target = child.get();
                var carrier = settler.get();
                if (tookAt.get() < 0 && carrier.getInventory().countItem(Items.CHEST) == 1) tookAt.set(now);
                if (restartedAt.get() < 0) {
                    if (tookAt.get() < 0 || CitizenController.inside(parent, carrier.getBlockX(), carrier.getBlockZ())) return;
                    // Переселенец с сундуком вне территории родителя: обход жителей родителя его больше не видит.
                    helper.assertTrue(session.warehouses().containers().forVillage(target.id().value()).isEmpty(), "Not placed before the restart");
                    helper.assertTrue(companions.stream().allMatch(villager -> migrating(villager, target)), "Companions are still tagged");
                    carrier.setNoAi(true);
                    companions.forEach(villager -> villager.setNoAi(true));
                    bootstrap.set(file.restart(bootstrap.get()));
                    var saved = file.loaded().villages().find(target.id()).orElse(null);
                    helper.assertTrue(saved != null && saved.state() == VillageState.ACTIVE && saved.center().equals(target.center())
                            && saved.radius() == target.radius(), "The founded settlement must survive the file: " + saved);
                    helper.assertTrue(file.loaded().warehouses().containers().forVillage(parent.id().value()).size() == 1, "Parent storage survives the file");
                    helper.assertTrue(bootstrap.get().economy(server).orElseThrow().ledger(parent.id()).reservedBy("task:settle:" + carrier.getUUID()) == 0,
                            "No settle reservation after the chest was taken");
                    founding.set(VillageFounding.create(bootstrap.get(), DISTANCE));
                    migration.set(VillageMigration.create(bootstrap.get()));
                    restartedAt.set(now);
                    return;
                }
                int since = now - restartedAt.get();
                if (since < 400) {
                    helper.assertTrue(SettlerTag.of(carrier, target) && carrier.getInventory().countItem(Items.CHEST) == 1,
                            "The settler keeps the tag and the chest while the session is down: " + carrier.getTags());
                } else if (since == 400) {
                    // Обход основания нового экземпляра (400 тиков) подхватывает переселенца; ИИ возвращается.
                    helper.assertTrue(!CitizenController.inside(parent, carrier.getBlockX(), carrier.getBlockZ()), "The settler waits outside the parent");
                    carrier.setNoAi(false);
                } else if (since == VillageMigration.CHECK_TICKS / 2) {
                    helper.assertTrue(companions.stream().allMatch(villager -> migrating(villager, target)), "Companions wait for the new migration");
                    companions.forEach(villager -> villager.setNoAi(false));
                }
                if (placedAt.get() < 0 && !session.warehouses().containers().forVillage(target.id().value()).isEmpty()) {
                    helper.assertTrue(since > 400, "Placed only by the new session, tick " + now);
                    placedAt.set(now);
                }
                if (arrive(helper, target, companions, arrived) && arrivedAt.get() < 0) {
                    helper.assertTrue(since > VillageMigration.CHECK_TICKS / 2, "Companions are led by the new session");
                    arrivedAt.set(now);
                }
            }));
        }
        helper.succeedWhen(() -> ColonyArena.checked(helper, () -> {
            var target = child.get();
            var carrier = settler.get();
            helper.assertTrue(restartedAt.get() >= 0 && placedAt.get() >= 0 && arrivedAt.get() >= 0, "Founding not finished: founded " + foundedAt
                    + ", chest taken " + tookAt + ", restart " + restartedAt + ", placed " + placedAt + ", companions arrived " + arrivedAt
                    + describe(carrier, companions));
            var session = bootstrap.get().session(server).orElseThrow();
            var placed = assertSettled(helper, bootstrap.get(), session, home, target, carrier, companions,
                    helper.absolutePos(new BlockPos(1, ColonyArena.GROUND, 1)), helper.absolutePos(new BlockPos(102, ColonyArena.GROUND, 62)));
            helper.assertTrue(session.villages().villages().size() == 2, "No second founding: " + session.villages().villages());
            finished.set(true);
            ModConstants.LOGGER.info("[AUL Colonies test] P11 restart: settlement {} at tick {}, chest taken at tick {}, restart at tick {},"
                            + " storage at {} on tick {}, {} companions arrived at tick {}", target.id().value(), foundedAt.get(), tookAt.get(),
                    restartedAt.get(), placed, placedAt.get(), companions.size(), arrivedAt.get());
            bootstrap.get().stop(server);
            file.close();
            ColonyArena.release(helper);
        }));
    }

    /**
     * Основание не состоялось: стена поперёк арены не пускает переселенца к месту. Через два игровых дня от регистрации
     * ({@code SettlerWork.GIVE_UP_TICKS} = 48 000 настоящих тиков; тестовый сервер тикает без пауз) поселение помечается
     * заброшенным, переселенец несёт сундук домой, и общий шаг сдачи груза кладёт его на склад родителя. Спутников
     * переселение отпускает через игровой день без прибытия. Сверка: сундук-предмет ровно один и лежит на складе родителя,
     * блоков сундука, кроме склада, нет, роли и теги сняты, резерв снят.
     */
    @GameTest(structure = ColonyArena.FOUNDING, environment = "aul_colonies_test:founding_abandoned", maxTicks = ABANDON_TICKS + 100, skyAccess = true)
    public void foundingIsAbandonedAfterTwoDaysAndTheChestReturnsToTheParentStorage(GameTestHelper helper) {
        var level = helper.getLevel();
        var server = level.getServer();
        ColonyArena.floor(helper, 104, 64, Blocks.STONE);
        for (int z = 1; z < 63; z++) for (int y = ColonyArena.GROUND; y <= ColonyArena.GROUND + 2; y++) {
            helper.setBlock(new BlockPos(WALL_X, y, z), Blocks.STONE);
        }
        int wall = helper.absolutePos(new BlockPos(WALL_X, 0, 0)).getX();
        var config = ColonyArena.noQuotas();
        var bootstrap = new ModBootstrap(config, "1.0", "1.21.11", ignored -> new ServerSession(config));
        bootstrap.start(server);
        var session = bootstrap.session(server).orElseThrow();
        var home = parent(helper, session, PARENT_X, PARENT_Z);
        var parent = home.village();
        var founding = VillageFounding.create(bootstrap, DISTANCE);
        var migration = VillageMigration.create(bootstrap);

        var child = new AtomicReference<Village>();
        var settler = new AtomicReference<Villager>();
        var companions = new ArrayList<Villager>();
        var foundedAt = new AtomicInteger(-1);
        var tookAt = new AtomicInteger(-1);
        var releasedAt = new AtomicInteger(-1);
        var abandonedAt = new AtomicInteger(-1);
        var returnedAt = new AtomicInteger(-1);
        var foundedGameTime = new java.util.concurrent.atomic.AtomicLong();
        var finished = new AtomicBoolean();
        for (int tick = 1; tick <= ABANDON_TICKS; tick++) {
            int now = tick;
            helper.runAtTickTime(tick, () -> ColonyArena.guard(helper, () -> {
                if (finished.get()) return;
                bootstrap.tick(server);
                founding.tick(server);
                migration.tick(server);
                if (now == 1) assertReady(helper, bootstrap, session, parent);
                if (child.get() == null) {
                    var site = helper.absolutePos(new BlockPos(PARENT_X + DISTANCE, ColonyArena.GROUND, PARENT_Z));
                    founded(helper, session, home, site, now, child, settler, companions);
                    if (child.get() != null) {
                        foundedAt.set(now);
                        foundedGameTime.set(level.getGameTime());
                    }
                    return;
                }
                var target = child.get();
                var carrier = settler.get();
                if (tookAt.get() < 0 && carrier.getInventory().countItem(Items.CHEST) == 1) tookAt.set(now);
                helper.assertTrue(carrier.getBlockX() < wall && session.warehouses().containers().forVillage(target.id().value()).isEmpty(),
                        "The wall keeps the settler from the site: " + carrier.blockPosition());
                if (releasedAt.get() < 0 && companions.stream().noneMatch(villager -> migrating(villager, target))) releasedAt.set(now);
                var state = session.villages().find(target.id()).map(Village::state).orElse(null);
                if (abandonedAt.get() < 0 && state == VillageState.ABANDONED) {
                    long age = level.getGameTime() - foundedGameTime.get();
                    helper.assertTrue(age > GIVE_UP_TICKS && age <= GIVE_UP_TICKS + 20, "Abandoned right after two game days, age " + age);
                    helper.assertTrue(!SettlerTag.any(carrier) && carrier.getInventory().countItem(Items.CHEST) == 1,
                            "The settler turns home with the chest: " + carrier.getTags());
                    abandonedAt.set(now);
                }
                if (abandonedAt.get() < 0) {
                    helper.assertTrue(state == VillageState.ACTIVE, "Active until two game days pass: " + state);
                    return;
                }
                if (returnedAt.get() < 0 && ColonyArena.contents(home.chest()).getOrDefault("minecraft:chest", 0L) == 1) returnedAt.set(now);
            }));
        }
        helper.succeedWhen(() -> ColonyArena.checked(helper, () -> {
            var target = child.get();
            var carrier = settler.get();
            helper.assertTrue(target != null && abandonedAt.get() >= 0 && returnedAt.get() >= 0, "Abandonment not finished: founded " + foundedAt
                    + ", chest taken " + tookAt + ", companions released " + releasedAt + ", abandoned " + abandonedAt + ", returned " + returnedAt
                    + describe(carrier, companions));
            helper.assertTrue(tookAt.get() > 0 && releasedAt.get() > 0, "Chest taken and companions released: " + tookAt + ", " + releasedAt);
            helper.assertTrue(session.villages().find(target.id()).map(Village::state).orElse(null) == VillageState.ABANDONED, "Child abandoned");
            helper.assertTrue(session.villages().villages().size() == 2, "No other founding: " + session.villages().villages());
            helper.assertTrue(session.warehouses().containers().forVillage(target.id().value()).isEmpty(), "No storage in the abandoned settlement");
            // Сверка: один сундук-предмет вернулся на склад родителя, нового блока сундука нет.
            helper.assertTrue(ColonyArena.contents(home.chest()).getOrDefault("minecraft:chest", 0L) == 1, "The chest is back in the parent storage");
            long elsewhere = ColonyArena.dropped(helper).getOrDefault("minecraft:chest", 0L)
                    + home.villagers().stream().mapToLong(villager -> villager.getInventory().countItem(Items.CHEST)).sum();
            helper.assertTrue(elsewhere == 0, "No other chest items, found " + elsewhere);
            helper.assertTrue(chestBlocks(level, helper.absolutePos(new BlockPos(1, ColonyArena.GROUND, 1)),
                    helper.absolutePos(new BlockPos(102, ColonyArena.GROUND, 62))) == 1, "Only the parent storage chest stands");
            helper.assertTrue(CitizenRoles.get(carrier).orElse(null) == Profession.UNASSIGNED && !CitizenRoles.pinned(carrier) && !SettlerTag.any(carrier)
                            && carrier.getTags().stream().noneMatch(tag -> tag.startsWith("aul_colonies.handover.")),
                    "Settler role, tag and handover cleared: " + carrier.getTags());
            helper.assertTrue(CitizenRoles.home(carrier).filter(parent.id()::equals).isPresent(), "The settler still lives in the parent: " + carrier.getTags());
            helper.assertTrue(bootstrap.economy(server).orElseThrow().ledger(parent.id()).reservedBy("task:settle:" + carrier.getUUID()) == 0,
                    "Settle reservation released");
            for (var villager : companions) {
                helper.assertTrue(!migrating(villager, target) && CitizenRoles.home(villager).filter(parent.id()::equals).isPresent(),
                        "Companion released and still from the parent: " + villager.getTags());
            }
            finished.set(true);
            ModConstants.LOGGER.info("[AUL Colonies test] P11 abandoned: settlement {} at tick {}, chest taken at tick {}, companions released at tick {},"
                            + " abandoned at tick {}, chest back in the parent storage at tick {}", target.id().value(), foundedAt.get(), tookAt.get(),
                    releasedAt.get(), abandonedAt.get(), returnedAt.get());
            bootstrap.stop(server);
            ColonyArena.release(helper);
        }));
    }

    /**
     * Настоящее расстояние основания: экземпляр основания с расстояниями игры (176, 192, 208). Местность — плато 240×64 с
     * холмом, прудом и деревьями, построенное тестом в стороне от сетки тестов (на 320 блоков севернее арены); нужные чанки
     * тест держит загруженными сам ({@code setChunkForced}), мод ничего не загружает. Между деревнями стоит игрок (серверный
     * игрок теста, клиент {@code en_us}): он получает оба сообщения — об основании и о складе. Проверки: поселение в 176
     * блоках к востоку на первой проверке, резерв {@code task:settle:<UUID>} у родителя, переселенец проходит 176 блоков и
     * ставит склад, спутники приходят, сверка сундука.
     */
    @GameTest(structure = ColonyArena.COLONY, environment = "aul_colonies_test:founding_far", maxTicks = FAR_TICKS + 100, skyAccess = true)
    public void foundingAtTheRealDistanceOf176BlocksWithAPlayerBetween(GameTestHelper helper) {
        var level = helper.getLevel();
        var server = level.getServer();
        var forced = forceChunks(helper, new BlockPos(-32, 0, FAR_Z0 - 32), new BlockPos(FAR_SIZE_X + 32, 0, FAR_Z0 + FAR_SIZE_Z + 32));
        plateau(helper);
        var defaults = ColonyArena.noQuotas();
        var villages = defaults.villages();
        // Без автообнаружения: в плоском мире под плато может стоять ванильная деревня генерации, сценарий не о ней.
        var config = new AulConfig(defaults.schemaVersion(), defaults.general(), new AulConfig.Villages(false, villages.maxVillagesPerDimension(),
                villages.discoveryIntervalTicks(), villages.discoveryRadius(), villages.minimumVillagers(), villages.minimumBeds()),
                defaults.citizens(), defaults.economy(), defaults.construction(), defaults.worldGeneration(), defaults.simulation());
        var bootstrap = new ModBootstrap(config, "1.0", "1.21.11", ignored -> new ServerSession(config));
        bootstrap.start(server);
        var session = bootstrap.session(server).orElseThrow();
        int parentZ = FAR_Z0 + FAR_SIZE_Z / 2;
        var home = parent(helper, session, FAR_PARENT_X, parentZ);
        var parent = home.village();
        var witness = Witness.join(helper, new BlockPos(FAR_PARENT_X + 88, ColonyArena.GROUND, parentZ + 20));
        var founding = VillageFounding.create(bootstrap, GAME_DISTANCES);
        var migration = VillageMigration.create(bootstrap);
        var site = helper.absolutePos(new BlockPos(FAR_PARENT_X + GAME_DISTANCES[0], ColonyArena.GROUND, parentZ));

        var child = new AtomicReference<Village>();
        var settler = new AtomicReference<Villager>();
        var companions = new ArrayList<Villager>();
        var arrived = new HashSet<Villager>();
        var foundedAt = new AtomicInteger(-1);
        var reservedAt = new AtomicInteger(-1);
        var tookAt = new AtomicInteger(-1);
        var placedAt = new AtomicInteger(-1);
        var arrivedAt = new AtomicInteger(-1);
        var finished = new AtomicBoolean();
        for (int tick = 1; tick <= FAR_TICKS; tick++) {
            int now = tick;
            helper.runAtTickTime(tick, () -> ColonyArena.guard(helper, () -> {
                if (finished.get()) return;
                bootstrap.tick(server);
                founding.tick(server);
                migration.tick(server);
                if (now == 1) assertReady(helper, bootstrap, session, parent);
                if (child.get() == null) {
                    founded(helper, session, home, site, now, child, settler, companions);
                    if (child.get() == null) {
                        helper.assertTrue(witness.count("set out to found", "отправились основать") == 0, "No founding message before the founding");
                        return;
                    }
                    foundedAt.set(now);
                    var center = child.get().center();
                    long dx = center.x() - parent.center().x(), dz = center.z() - parent.center().z();
                    helper.assertTrue(dx == GAME_DISTANCES[0] && dz == 0 && center.y() == site.getY(), "Settlement 176 blocks east on the plateau: " + center);
                    helper.assertTrue(witness.count("set out to found", "отправились основать") == 1, "The player hears about the founding: " + witness.messages);
                    return;
                }
                var target = child.get();
                var carrier = settler.get();
                var ledger = bootstrap.economy(server).orElseThrow().ledger(parent.id());
                if (reservedAt.get() < 0 && ledger.reservedBy("task:settle:" + carrier.getUUID()) == 1) reservedAt.set(now);
                if (tookAt.get() < 0 && carrier.getInventory().countItem(Items.CHEST) == 1) {
                    tookAt.set(now);
                    helper.assertTrue(ColonyArena.contents(home.chest()).getOrDefault("minecraft:chest", 0L) == 0, "Chest left the storage");
                }
                if (placedAt.get() < 0 && !session.warehouses().containers().forVillage(target.id().value()).isEmpty()) {
                    placedAt.set(now);
                    helper.assertTrue(witness.count("settler placed its storage chest", "переселенец поставил сундук склада") == 1,
                            "The player hears about the storage: " + witness.messages);
                }
                if (arrive(helper, target, companions, arrived) && arrivedAt.get() < 0) arrivedAt.set(now);
            }));
        }
        helper.succeedWhen(() -> ColonyArena.checked(helper, () -> {
            var target = child.get();
            var carrier = settler.get();
            helper.assertTrue(target != null && placedAt.get() >= 0 && arrivedAt.get() >= 0, "Founding not finished: founded " + foundedAt
                    + ", reserved " + reservedAt + ", chest taken " + tookAt + ", placed " + placedAt + ", companions arrived " + arrivedAt
                    + describe(carrier, companions));
            helper.assertTrue(reservedAt.get() > foundedAt.get() && reservedAt.get() <= tookAt.get(), "The chest is taken under task:settle: reserved "
                    + reservedAt + ", taken " + tookAt);
            var placed = assertSettled(helper, bootstrap, session, home, target, carrier, companions,
                    helper.absolutePos(new BlockPos(1, ColonyArena.GROUND, FAR_Z0 + 1)),
                    helper.absolutePos(new BlockPos(FAR_SIZE_X - 2, ColonyArena.GROUND + 4, FAR_Z0 + FAR_SIZE_Z - 2)));
            helper.assertTrue(session.villages().villages().size() == 2, "One founding: " + session.villages().villages());
            finished.set(true);
            ModConstants.LOGGER.info("[AUL Colonies test] P11 far founding: settlement {} {} blocks east at tick {}, reserved at tick {}, chest taken at tick {},"
                            + " storage at {} on tick {}, {} companions arrived at tick {}; player messages {}", target.id().value(), GAME_DISTANCES[0],
                    foundedAt.get(), reservedAt.get(), tookAt.get(), placed, placedAt.get(), companions.size(), arrivedAt.get(), witness.messages);
            bootstrap.stop(server);
            witness.leave();
            clearPlateau(helper);
            forced.forEach(chunk -> level.setChunkForced(chunk.x, chunk.z, false));
        }));
    }

    // --- общие шаги сценариев ---

    /**
     * Родитель с центром в относительной точке {@code (x, z)}: склад из одного сундука с сундуком-предметом, три метки домов
     * мода и 12 жителей без ИИ (9 закреплены, один из закреплённых — мэр) — уровень «село».
     */
    private static Parent parent(GameTestHelper helper, ServerSession session, int x, int z) {
        var level = helper.getLevel();
        var parent = ColonyArena.village(helper, x, z, RADIUS);
        session.villages().register(parent);
        var chestPos = new BlockPos(x, ColonyArena.GROUND, z + 5);
        helper.setBlock(chestPos, Blocks.CHEST);
        var absolute = helper.absolutePos(chestPos);
        helper.assertTrue(SettlementContainers.register(level, parent, session.warehouses(), absolute).outcome().success(), "Parent chest must be registered");
        var chest = (ChestBlockEntity) level.getBlockEntity(absolute);
        chest.setItem(0, new ItemStack(Items.CHEST, 1));
        // Три дома мода по меткам построек: вместе с 12 жителями это уровень «село».
        for (int i = 0; i < 3; i++) {
            var marker = helper.spawn(EntityType.MARKER, new BlockPos(x - 4 + i * 4, ColonyArena.GROUND, z + 8));
            marker.addTag("aul_colonies.building");
            marker.addTag("aul_colonies.building.village." + parent.id().value());
            marker.addTag("aul_colonies.building.blueprint." + VillageDevelopment.BLUEPRINT);
            marker.addTag("aul_colonies.building.turns.0");
        }
        var villagers = new ArrayList<Villager>();
        for (int i = 0; i < 12; i++) {
            var villager = ColonyArena.villager(helper, x - 8 + (i % 6) * 3, z - 5 + (i / 6) * 3, false);
            if (i % 4 != 0) CitizenRoles.setPinned(villager, true);
            villagers.add(villager);
        }
        // Мэр — закреплённый житель: действующий мэр сохраняет должность, и выбор переселенца не зависит от UUID мэра.
        villagers.get(1).addTag(VillageGovernance.MAYOR_TAG);
        return new Parent(parent, chest, List.copyOf(villagers));
    }

    /** План развития родителя на первом тике: 12 жителей, свободных кроватей нет, деревня готова основать дочернюю. */
    private static void assertReady(GameTestHelper helper, ModBootstrap bootstrap, ServerSession session, Village parent) {
        var server = helper.getLevel().getServer();
        var plan = bootstrap.development(server).orElseThrow().evaluate(server, session, bootstrap.economy(server).orElseThrow(), parent);
        helper.assertTrue(plan.input().residents() == 12 && plan.input().freeBeds() <= 0
                && VillageFounding.ready(helper.getLevel(), parent, java.util.Optional.of(plan)), "Parent must be ready to found: " + plan);
    }

    /**
     * Ждёт основания: на первой проверке (тик 2000) зарегистрировано ровно одно новое поселение в точке {@code site}; один
     * житель — переселенец с закреплённой ролью и тегом, двое без роли — спутники с тегом переселения, закреплённые остаются.
     * Переселенцу и спутникам включается ИИ.
     */
    private static void founded(GameTestHelper helper, ServerSession session, Parent home, BlockPos site, int now, AtomicReference<Village> child,
                                AtomicReference<Villager> settler, List<Villager> companions) {
        var registered = session.villages().villages().stream().filter(village -> !village.id().equals(home.village().id())).toList();
        if (registered.isEmpty()) return;
        helper.assertTrue(now == VillageFounding.CHECK_TICKS / 3, "Founding at the first check, tick " + now);
        helper.assertTrue(registered.size() == 1, "One settlement founded: " + registered);
        var found = registered.getFirst();
        helper.assertTrue(found.center().x() == site.getX() && found.center().z() == site.getZ() && found.radius() == RADIUS
                && found.state() == VillageState.ACTIVE, "Child at " + site + ": " + found);
        helper.assertTrue(session.warehouses().containers().forVillage(found.id().value()).isEmpty(), "No storage before the settler");
        for (var villager : home.villagers()) {
            if (SettlerTag.of(villager, found)) {
                helper.assertTrue(settler.get() == null, "One settler");
                settler.set(villager);
            } else if (migrating(villager, found)) {
                companions.add(villager);
            }
        }
        var first = settler.get();
        helper.assertTrue(first != null, "Settler chosen");
        helper.assertTrue(CitizenRoles.get(first).orElse(null) == Profession.SETTLER && CitizenRoles.pinned(first),
                "Settler role is pinned: " + first.getTags());
        helper.assertTrue(companions.size() == 2, "Two companions without a role: " + companions.size());
        for (var villager : home.villagers()) {
            if (CitizenRoles.pinned(villager) && villager != first) helper.assertTrue(!companions.contains(villager), "Pinned stay home");
        }
        first.setNoAi(false);
        companions.forEach(villager -> villager.setNoAi(false));
        child.set(found);
    }

    /**
     * Тег переселения снимается в тот же тик, когда спутник вошёл на территорию; потом он свободно гуляет. {@code true} —
     * все спутники пришли.
     */
    private static boolean arrive(GameTestHelper helper, Village target, List<Villager> companions, Set<Villager> arrived) {
        for (var villager : companions) {
            if (arrived.contains(villager) || migrating(villager, target)) continue;
            helper.assertTrue(CitizenController.inside(target, villager.getBlockX(), villager.getBlockZ())
                    && CitizenRoles.home(villager).filter(target.id()::equals).isPresent(), "Companion arrived into the child: " + villager.getTags());
            arrived.add(villager);
        }
        return arrived.size() == companions.size();
    }

    /**
     * Итог основания: один склад нового поселения у центра; сундук-предмет израсходован (его нет ни на складах, ни у
     * жителей, ни на земле), блоков сундука в {@code from..to} ровно два; роль переселенца снята, дом — новое поселение,
     * резерв снят; спутники живут в новом поселении, в родителе остались 9. Возвращает место склада.
     */
    private static BlockPos assertSettled(GameTestHelper helper, ModBootstrap bootstrap, ServerSession session, Parent home, Village target,
                                          Villager carrier, List<Villager> companions, BlockPos from, BlockPos to) {
        var level = helper.getLevel();
        var storage = session.warehouses().containers().forVillage(target.id().value());
        helper.assertTrue(storage.size() == 1, "One storage container of the child: " + storage);
        var block = storage.getFirst().blocks().getFirst();
        var placed = new BlockPos(block.x(), block.y(), block.z());
        var center = target.center();
        helper.assertTrue(level.getBlockState(placed).is(Blocks.CHEST) && Math.abs(placed.getX() - center.x()) <= 4
                && Math.abs(placed.getZ() - center.z()) <= 4, "Chest placed near the centre: " + placed);
        long items = ColonyArena.contents(home.chest()).getOrDefault("minecraft:chest", 0L)
                + ColonyArena.contents((ChestBlockEntity) level.getBlockEntity(placed)).getOrDefault("minecraft:chest", 0L)
                + level.getEntitiesOfClass(net.minecraft.world.entity.item.ItemEntity.class, new AABB(from.getX(), from.getY() - 8, from.getZ(),
                        to.getX() + 1, to.getY() + 8, to.getZ() + 1), drop -> drop.getItem().is(Items.CHEST)).stream()
                        .mapToLong(drop -> drop.getItem().getCount()).sum()
                + home.villagers().stream().mapToLong(villager -> villager.getInventory().countItem(Items.CHEST)).sum();
        helper.assertTrue(items == 0, "The chest item must be spent, found " + items);
        long chests = chestBlocks(level, from, to);
        helper.assertTrue(chests == 2, "Parent chest and the new storage chest only, got " + chests);
        helper.assertTrue(CitizenRoles.get(carrier).orElse(null) == Profession.UNASSIGNED && !CitizenRoles.pinned(carrier),
                "Settler role removed: " + carrier.getTags());
        helper.assertTrue(CitizenRoles.home(carrier).filter(target.id()::equals).isPresent() && !SettlerTag.any(carrier),
                "Settler lives in the child: " + carrier.getTags());
        var economy = bootstrap.economy(level.getServer()).orElseThrow();
        helper.assertTrue(economy.ledger(home.village().id()).reservedBy("task:settle:" + carrier.getUUID()) == 0, "Settle reservation released");
        for (var villager : companions) {
            helper.assertTrue(CitizenRoles.home(villager).filter(target.id()::equals).isPresent(), "Companion lives in the child: " + villager.getTags());
        }
        helper.assertTrue(CitizenController.residents(level, home.village()).size() == 12 - 1 - companions.size(), "The rest stay in the parent");
        helper.assertTrue(session.villages().find(target.id()).map(Village::state).orElse(null) == VillageState.ACTIVE, "Child stays active");
        return placed;
    }

    private static long chestBlocks(ServerLevel level, BlockPos from, BlockPos to) {
        long result = 0;
        for (var pos : BlockPos.betweenClosed(from, to)) if (level.getBlockState(pos).is(Blocks.CHEST)) result++;
        return result;
    }

    private static String describe(Villager carrier, List<Villager> companions) {
        return (carrier == null ? "" : ", settler at " + carrier.blockPosition() + " tags " + carrier.getTags()
                + " chests " + carrier.getInventory().countItem(Items.CHEST))
                + ", companions " + companions.stream().map(villager -> villager.blockPosition() + " " + villager.getTags() + companion(villager)).toList()
                + (carrier == null ? "" : ", day time " + carrier.level().getDayTime() % 24000);
    }

    /** Диагностика спутника, не дошедшего до нового поселения: цель ходьбы, точка сбора, кровать, сон и ИИ. */
    private static String companion(Villager villager) {
        var brain = villager.getBrain();
        return " walk " + brain.getMemory(net.minecraft.world.entity.ai.memory.MemoryModuleType.WALK_TARGET).map(target -> target.getTarget().currentBlockPosition().toShortString()).orElse("-")
                + ", meeting " + brain.getMemory(net.minecraft.world.entity.ai.memory.MemoryModuleType.MEETING_POINT).map(point -> point.pos().toShortString()).orElse("-")
                + ", home " + brain.getMemory(net.minecraft.world.entity.ai.memory.MemoryModuleType.HOME).map(point -> point.pos().toShortString()).orElse("-")
                + ", activity " + brain.getActiveNonCoreActivity().map(Object::toString).orElse("-")
                + (villager.isSleeping() ? ", sleeping" : "") + (villager.isNoAi() ? ", no AI" : "");
    }

    private static boolean migrating(Villager villager, Village target) {
        return villager.getTags().contains("aul_colonies.migrant." + target.id().value());
    }

    /** Тег переселенца {@code aul_colonies.settle.<UUID>}. */
    private static final class SettlerTag {
        static boolean of(Villager villager, Village target) {
            return villager.getTags().contains("aul_colonies.settle." + target.id().value());
        }

        static boolean any(Villager villager) {
            return villager.getTags().stream().anyMatch(tag -> tag.startsWith("aul_colonies.settle."));
        }
    }

    // --- плато сценария настоящего расстояния ---

    /**
     * Держит загруженными чанки прямоугольника (относительные X и Z) и загружает их сразу. Возвращает чанки, которые
     * сценарий сделал постоянными сам, — их он и отпускает в конце.
     */
    private static List<ChunkPos> forceChunks(GameTestHelper helper, BlockPos from, BlockPos to) {
        var level = helper.getLevel();
        var a = helper.absolutePos(from);
        var b = helper.absolutePos(to);
        var forced = new ArrayList<ChunkPos>();
        for (int x = Math.min(a.getX(), b.getX()) >> 4; x <= Math.max(a.getX(), b.getX()) >> 4; x++) {
            for (int z = Math.min(a.getZ(), b.getZ()) >> 4; z <= Math.max(a.getZ(), b.getZ()) >> 4; z++) {
                if (level.setChunkForced(x, z, true)) forced.add(new ChunkPos(x, z));
                level.getChunk(x, z);
            }
        }
        return forced;
    }

    /**
     * Плато 240×64 на высоте пола арен ({@link ColonyArena#FLOOR}): трава на камне, стена в два блока по краю. Рельеф: холм
     * высотой до 3 блоков ступенями по одному (поперёк пути между деревнями), пруд в стороне от прямой и несколько дубов.
     */
    private static void plateau(GameTestHelper helper) {
        for (int x = 0; x < FAR_SIZE_X; x++) for (int z = 0; z < FAR_SIZE_Z; z++) {
            var top = new BlockPos(x, ColonyArena.FLOOR, FAR_Z0 + z);
            helper.setBlock(top.below(), Blocks.STONE);
            boolean edge = x == 0 || z == 0 || x == FAR_SIZE_X - 1 || z == FAR_SIZE_Z - 1;
            if (edge) {
                helper.setBlock(top, Blocks.STONE);
                helper.setBlock(top.above(), Blocks.STONE);
                helper.setBlock(top.above(2), Blocks.STONE);
                continue;
            }
            int hill = Math.max(0, 3 - Math.max(Math.abs(x - 108), Math.abs(z - 32)) / 4);
            for (int y = 0; y < hill; y++) helper.setBlock(top.above(y), Blocks.DIRT);
            boolean pond = x >= 60 && x <= 69 && z >= 44 && z <= 52;
            helper.setBlock(top.above(hill), pond ? Blocks.WATER : Blocks.GRASS_BLOCK);
        }
        for (var tree : List.of(new BlockPos(50, 0, 12), new BlockPos(80, 0, 54), new BlockPos(140, 0, 50), new BlockPos(150, 0, 12))) {
            var base = new BlockPos(tree.getX(), ColonyArena.GROUND, FAR_Z0 + tree.getZ());
            var leaves = Blocks.OAK_LEAVES.defaultBlockState().setValue(LeavesBlock.PERSISTENT, true);
            for (int dy = 2; dy <= 4; dy++) for (int dx = -2; dx <= 2; dx++) for (int dz = -2; dz <= 2; dz++) {
                if (dy == 4 && Math.abs(dx) + Math.abs(dz) > 2) continue;
                helper.setBlock(base.offset(dx, dy, dz), leaves);
            }
            for (int dy = 0; dy < 4; dy++) helper.setBlock(base.above(dy), Blocks.OAK_LOG);
        }
    }

    /** Убирает с плато жителей (с тегами-пассажирами) и метки мода; блоки плато остаются — они вне сетки тестов. */
    private static void clearPlateau(GameTestHelper helper) {
        var from = helper.absolutePos(new BlockPos(0, 0, FAR_Z0));
        var to = helper.absolutePos(new BlockPos(FAR_SIZE_X, ColonyArena.GROUND + 16, FAR_Z0 + FAR_SIZE_Z));
        var box = new AABB(Math.min(from.getX(), to.getX()), from.getY(), Math.min(from.getZ(), to.getZ()),
                Math.max(from.getX(), to.getX()), to.getY(), Math.max(from.getZ(), to.getZ()));
        for (var villager : helper.getLevel().getEntitiesOfClass(Villager.class, box)) {
            villager.getPassengers().forEach(Entity::discard);
            villager.discard();
        }
        helper.getLevel().getEntities(EntityType.MARKER, box, marker -> marker.getTags().stream().anyMatch(tag -> tag.startsWith("aul_colonies.")))
                .forEach(Entity::discard);
    }

    /** Серверный игрок теста, который запоминает системные сообщения (клиент по умолчанию — {@code en_us}). */
    private static final class Witness extends ServerPlayer {
        final List<String> messages = new CopyOnWriteArrayList<>();

        private Witness(MinecraftServer server, ServerLevel level, GameProfile profile, ClientInformation information) {
            super(server, level, profile, information);
        }

        /** Игрок входит на сервер так же, как {@code GameTestHelper.makeMockServerPlayerInLevel}, и встаёт в точку {@code rel}. */
        static Witness join(GameTestHelper helper, BlockPos rel) {
            var level = helper.getLevel();
            var server = level.getServer();
            var profile = new GameProfile(UUID.randomUUID(), "aul-witness");
            var cookie = CommonListenerCookie.createInitial(profile, false);
            var player = new Witness(server, level, profile, cookie.clientInformation());
            // Полное имя: внутри наследника ServerPlayer простое имя Connection — это WaypointTransmitter.Connection.
            var connection = new net.minecraft.network.Connection(PacketFlow.SERVERBOUND);
            new io.netty.channel.embedded.EmbeddedChannel(connection);
            server.getPlayerList().placeNewPlayer(connection, player, cookie);
            var pos = helper.absolutePos(rel);
            player.setPos(pos.getX() + 0.5, pos.getY(), pos.getZ() + 0.5);
            return player;
        }

        @Override
        public void sendSystemMessage(Component message) {
            messages.add(message.getString());
            super.sendSystemMessage(message);
        }

        @Override
        public GameType gameMode() {
            return GameType.CREATIVE;
        }

        /** Сколько сообщений содержат английский или русский фрагмент. */
        long count(String english, String russian) {
            return messages.stream().filter(text -> text.contains(english) || text.contains(russian)).count();
        }

        void leave() {
            level().getServer().getPlayerList().remove(this);
        }
    }
}
