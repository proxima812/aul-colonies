package net.aulcolonies;

import net.aulcolonies.citizen.CitizenRoles;
import net.aulcolonies.citizen.Profession;
import net.aulcolonies.core.ModBootstrap;
import net.aulcolonies.core.ModConstants;
import net.aulcolonies.core.ServerSession;
import net.aulcolonies.integration.fabric.CitizenController;
import net.aulcolonies.integration.fabric.SettlementContainers;
import net.aulcolonies.integration.fabric.VillageDevelopment;
import net.aulcolonies.integration.fabric.VillageFounding;
import net.aulcolonies.integration.fabric.VillageMigration;
import net.aulcolonies.village.Village;
import net.aulcolonies.village.VillageState;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.ChestBlockEntity;

import java.util.ArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Основание дочерней деревни P11 ({@link VillageFounding}, переселенец {@code SettlerWork}) без команд: проверка основания
 * на 2000-м тике (треть интервала 6000), переселенец берёт сундук со склада под резервом, несёт его к центру нового
 * поселения, ставит и регистрирует складом; спутники идут следом через переселение R9.
 *
 * <p>Единственное отступление от игры — расстояние: арена {@code founding_arena} в 104 блока, поэтому экземпляр основания
 * ищет место в 48 блоках ({@link VillageFounding#create}), а не в 176–208. 48 — ближайшее расстояние, при котором центр
 * нового поселения не ближе 32 блоков к краю территории родителя (радиус 12). Остальное — настоящие интервалы и проверки.
 * Квоты ролей нулевые, чтобы свободные жители не получили роль до основания; 9 из 12 жителей закреплены, у всех нет ИИ до
 * основания: жители с ИИ разбрелись бы с территории за 2000 тиков. После основания ИИ включается переселенцу и спутникам.
 * Сценарий — в своём тестовом окружении (утро, отдельный пакет): спутники с тегом переселения не встречаются с
 * переселением сценариев R9.
 */
public final class VillageFoundingGameTest {
    private static final int TICKS = 4800;
    private static final int RADIUS = 12;
    private static final int DISTANCE = 48;
    private static final int PARENT_X = 16;
    private static final int PARENT_Z = 32;
    private static final BlockPos CHEST = new BlockPos(PARENT_X, ColonyArena.GROUND, PARENT_Z + 5);

    @GameTest(structure = ColonyArena.FOUNDING, environment = "aul_colonies_test:founding", maxTicks = TICKS + 100, skyAccess = true)
    public void largeVillageFoundsADaughterSettlementWithItsOwnChest(GameTestHelper helper) {
        var level = helper.getLevel();
        var server = level.getServer();
        ColonyArena.floor(helper, 104, 64, Blocks.STONE);
        var config = ColonyArena.noQuotas();
        var bootstrap = new ModBootstrap(config, "1.0", "1.21.11", ignored -> new ServerSession(config));
        bootstrap.start(server);
        var session = bootstrap.session(server).orElseThrow();
        var parent = ColonyArena.village(helper, PARENT_X, PARENT_Z, RADIUS);
        session.villages().register(parent);
        helper.setBlock(CHEST, Blocks.CHEST);
        var parentChestPos = helper.absolutePos(CHEST);
        helper.assertTrue(SettlementContainers.register(level, parent, session.warehouses(), parentChestPos).outcome().success(),
                "Parent chest must be registered");
        var parentChest = (ChestBlockEntity) level.getBlockEntity(parentChestPos);
        parentChest.setItem(0, new ItemStack(Items.CHEST, 1));
        // Три дома мода по меткам построек: вместе с 12 жителями это уровень «село».
        for (int i = 0; i < 3; i++) {
            var marker = helper.spawn(EntityType.MARKER, new BlockPos(PARENT_X - 4 + i * 4, ColonyArena.GROUND, PARENT_Z + 8));
            marker.addTag("aul_colonies.building");
            marker.addTag("aul_colonies.building.village." + parent.id().value());
            marker.addTag("aul_colonies.building.blueprint." + VillageDevelopment.BLUEPRINT);
            marker.addTag("aul_colonies.building.turns.0");
        }
        var villagers = new ArrayList<Villager>();
        for (int i = 0; i < 12; i++) {
            var villager = ColonyArena.villager(helper, 8 + (i % 6) * 3, 27 + (i / 6) * 3, false);
            if (i % 4 != 0) CitizenRoles.setPinned(villager, true);
            villagers.add(villager);
        }
        // Мэр — закреплённый житель: действующий мэр сохраняет должность, и выбор переселенца не зависит от UUID мэра.
        villagers.get(1).addTag(net.aulcolonies.integration.fabric.VillageGovernance.MAYOR_TAG);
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
                if (now == 1) {
                    var plan = bootstrap.development(server).orElseThrow().evaluate(server, session, bootstrap.economy(server).orElseThrow(), parent);
                    helper.assertTrue(plan.input().residents() == 12 && plan.input().freeBeds() <= 0 && VillageFounding.ready(level, parent, java.util.Optional.of(plan)),
                            "Parent must be ready to found: " + plan);
                }
                if (child.get() == null) {
                    var registered = session.villages().villages().stream().filter(village -> !village.id().equals(parent.id())).toList();
                    if (registered.isEmpty()) return;
                    helper.assertTrue(now == VillageFounding.CHECK_TICKS / 3, "Founding at the first check, tick " + now);
                    helper.assertTrue(registered.size() == 1, "One settlement founded: " + registered);
                    var found = registered.getFirst();
                    child.set(found);
                    foundedAt.set(now);
                    var site = helper.absolutePos(new BlockPos(PARENT_X + DISTANCE, ColonyArena.GROUND, PARENT_Z));
                    helper.assertTrue(found.center().x() == site.getX() && found.center().z() == site.getZ() && found.radius() == RADIUS
                            && found.state() == VillageState.ACTIVE, "Child at 48 blocks east: " + found);
                    helper.assertTrue(session.warehouses().containers().forVillage(found.id().value()).isEmpty(), "No storage before the settler");
                    for (var villager : villagers) {
                        if (villager.getTags().contains("aul_colonies.settle." + found.id().value())) {
                            helper.assertTrue(settler.get() == null, "One settler");
                            settler.set(villager);
                        } else if (villager.getTags().contains("aul_colonies.migrant." + found.id().value())) {
                            companions.add(villager);
                        }
                    }
                    var first = settler.get();
                    helper.assertTrue(first != null, "Settler chosen");
                    helper.assertTrue(CitizenRoles.get(first).orElse(null) == Profession.SETTLER && CitizenRoles.pinned(first),
                            "Settler role is pinned: " + first.getTags());
                    helper.assertTrue(companions.size() == 2, "Two companions without a role: " + companions.size());
                    for (var villager : villagers) {
                        if (CitizenRoles.pinned(villager) && villager != first) helper.assertTrue(!companions.contains(villager), "Pinned stay home");
                    }
                    first.setNoAi(false);
                    companions.forEach(villager -> villager.setNoAi(false));
                    return;
                }
                var target = child.get();
                var carrier = settler.get();
                if (tookAt.get() < 0 && carrier.getInventory().countItem(Items.CHEST) == 1) {
                    tookAt.set(now);
                    helper.assertTrue(ColonyArena.contents(parentChest).getOrDefault("minecraft:chest", 0L) == 0, "Chest left the storage");
                }
                if (placedAt.get() < 0 && !session.warehouses().containers().forVillage(target.id().value()).isEmpty()) placedAt.set(now);
                // Тег переселения снимается в тот же тик, когда спутник вошёл на территорию; потом он свободно гуляет.
                for (var villager : companions) {
                    if (arrived.contains(villager) || villager.getTags().contains("aul_colonies.migrant." + target.id().value())) continue;
                    helper.assertTrue(CitizenController.inside(target, villager.getBlockX(), villager.getBlockZ())
                            && CitizenRoles.home(villager).filter(target.id()::equals).isPresent(), "Companion arrived into the child: " + villager.getTags());
                    arrived.add(villager);
                }
                if (arrivedAt.get() < 0 && arrived.size() == companions.size()) arrivedAt.set(now);
            }));
        }
        helper.succeedWhen(() -> ColonyArena.checked(helper, () -> {
            var target = child.get();
            var carrier = settler.get();
            helper.assertTrue(target != null && placedAt.get() >= 0 && arrivedAt.get() >= 0, "Founding not finished: founded " + foundedAt
                    + ", chest taken " + tookAt + ", placed " + placedAt + ", companions arrived " + arrivedAt
                    + (carrier == null ? "" : ", settler at " + carrier.blockPosition() + " tags " + carrier.getTags()
                    + " chests " + carrier.getInventory().countItem(Items.CHEST))
                    + ", companions " + companions.stream().map(villager -> villager.blockPosition() + " " + villager.getTags()).toList());
            var storage = session.warehouses().containers().forVillage(target.id().value());
            helper.assertTrue(storage.size() == 1, "One storage container of the child: " + storage);
            var block = storage.getFirst().blocks().getFirst();
            var placed = new BlockPos(block.x(), block.y(), block.z());
            var center = target.center();
            helper.assertTrue(level.getBlockState(placed).is(Blocks.CHEST) && Math.abs(placed.getX() - center.x()) <= 4
                    && Math.abs(placed.getZ() - center.z()) <= 4, "Chest placed near the centre: " + placed);
            // Сверка: один сундук-предмет со склада родителя стал блоком склада нового поселения, второго не появилось.
            long items = ColonyArena.contents(parentChest).getOrDefault("minecraft:chest", 0L)
                    + ColonyArena.contents((ChestBlockEntity) level.getBlockEntity(placed)).getOrDefault("minecraft:chest", 0L)
                    + ColonyArena.dropped(helper).getOrDefault("minecraft:chest", 0L)
                    + villagers.stream().mapToLong(villager -> villager.getInventory().countItem(Items.CHEST)).sum();
            helper.assertTrue(items == 0, "The chest item must be spent, found " + items);
            long chestBlocks = 0;
            for (var pos : BlockPos.betweenClosed(helper.absolutePos(new BlockPos(1, ColonyArena.GROUND, 1)),
                    helper.absolutePos(new BlockPos(102, ColonyArena.GROUND, 62)))) {
                if (level.getBlockState(pos).is(Blocks.CHEST)) chestBlocks++;
            }
            helper.assertTrue(chestBlocks == 2, "Parent chest and the new storage chest only, got " + chestBlocks);
            // Переселенец: роль снята, не закреплён, домашняя деревня — новая; резерв сундука снят.
            helper.assertTrue(CitizenRoles.get(carrier).orElse(null) == Profession.UNASSIGNED && !CitizenRoles.pinned(carrier),
                    "Settler role removed: " + carrier.getTags());
            helper.assertTrue(CitizenRoles.home(carrier).filter(target.id()::equals).isPresent()
                    && carrier.getTags().stream().noneMatch(tag -> tag.startsWith("aul_colonies.settle.")), "Settler lives in the child: " + carrier.getTags());
            var economy = bootstrap.economy(server).orElseThrow();
            helper.assertTrue(economy.ledger(parent.id()).reservedBy("task:settle:" + carrier.getUUID()) == 0, "Settle reservation released");
            for (var villager : companions) {
                helper.assertTrue(CitizenRoles.home(villager).filter(target.id()::equals).isPresent(), "Companion lives in the child: " + villager.getTags());
            }
            helper.assertTrue(CitizenController.residents(level, parent).size() == 12 - 1 - companions.size(), "The rest stay in the parent");
            helper.assertTrue(session.villages().find(target.id()).map(Village::state).orElse(null) == VillageState.ACTIVE, "Child stays active");
            finished.set(true);
            ModConstants.LOGGER.info("[AUL Colonies test] P11 founding: settlement {} at tick {}, settler {} took the chest at tick {},"
                            + " storage at {} on tick {}, {} companions arrived at tick {}", target.id().value(), foundedAt.get(),
                    carrier.getUUID(), tookAt.get(), placed, placedAt.get(), companions.size(), arrivedAt.get());
            bootstrap.stop(server);
            ColonyArena.release(helper);
        }));
    }
}
