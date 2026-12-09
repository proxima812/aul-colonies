package net.aulcolonies;

import net.aulcolonies.citizen.CitizenRoles;
import net.aulcolonies.citizen.Profession;
import net.aulcolonies.core.ModBootstrap;
import net.aulcolonies.core.ModConstants;
import net.aulcolonies.core.ServerSession;
import net.aulcolonies.integration.fabric.SettlementContainers;
import net.aulcolonies.integration.fabric.VillageFounding;
import net.aulcolonies.village.Village;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.world.entity.ai.village.poi.PoiTypes;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.gamerules.GameRules;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Колокол дочернего поселения P11 ({@code BellPost}, {@code BellWork} в {@code BuilderWork}, норма {@code need:bell}) на
 * настоящем пути {@link ModBootstrap#tick} в приподнятой арене. Метка основания {@link VillageFounding#FOUNDED} ставится
 * на чанк центра напрямую (как после основания), колокол кладётся на склад. Строитель закреплён и имеет ИИ: он идёт к
 * складу, берёт колокол под резервом {@code task:bell:<UUID>}, идёт к центру и вешает его. Сверка предметов: колокол был
 * один — стал блоком, на складе, в инвентаре и на земле его нет.
 */
public final class BellGameTest {
    private static final int RADIUS = 12;
    private static final int TICKS = 1500;
    private static final String RESERVE = "task:bell:";

    // --- норма ---

    /**
     * У основанного модом поселения без колокола норма {@code need:bell} ×1 уходит игроку (колокол не крафтится и строителю
     * заказом не достаётся); у поселения без метки основания (ванильного) колокол не запрашивается. Колокол на складе закрывает норму.
     */
    @GameTest(structure = ColonyArena.COLONY, maxTicks = 100, skyAccess = true)
    public void foundedVillageAsksThePlayerForABellAndAStockedBellMeetsTheNorm(GameTestHelper helper) {
        var level = helper.getLevel();
        var server = level.getServer();
        ColonyArena.floor(helper, 64, 64, Blocks.GRASS_BLOCK);
        var world = world(helper, 16, 32, false);
        var plain = ColonyArena.village(helper, 48, 32, 8);
        world.session().villages().register(plain);
        var plainChest = chest(helper, world, plain, new BlockPos(48, ColonyArena.GROUND, 34));
        helper.runAtTickTime(5, () -> ColonyArena.checked(helper, () -> {
            var economy = world.bootstrap().economy(server).orElseThrow();
            var first = economy.requests().evaluate(server, world.session(), economy, world.village());
            helper.assertTrue(first.isPresent(), "The plan is computed");
            helper.assertTrue(first.get().plan().requests().stream().anyMatch(resolution -> resolution.request().id().startsWith("need:bell")),
                    "The bell norm is in the plan: " + first.get().plan().requests().stream().map(resolution -> resolution.request().id()).toList());
            helper.assertTrue(first.get().plan().player().getOrDefault("minecraft:bell", 0L) == 1
                            && first.get().plan().orders().stream().noneMatch(order -> order.item().id().equals("minecraft:bell")),
                    "One bell goes to the player, not to a craftsman: " + first.get().plan().player() + ", " + first.get().plan().orders());
            var other = economy.requests().evaluate(server, world.session(), economy, plain);
            helper.assertTrue(other.isPresent() && other.get().plan().requests().stream().noneMatch(resolution -> resolution.request().id().startsWith("need:bell"))
                            && other.get().plan().player().getOrDefault("minecraft:bell", 0L) == 0,
                    "A settlement without the founding mark does not ask for a bell: " + other.map(snapshot -> snapshot.plan().player()));
            world.chest().setItem(0, new ItemStack(Items.BELL));
            var met = economy.requests().evaluate(server, world.session(), economy, world.village());
            helper.assertTrue(met.isPresent() && met.get().plan().player().getOrDefault("minecraft:bell", 0L) == 0,
                    "A bell on the warehouse meets the norm: " + met.map(snapshot -> snapshot.plan().player()));
            helper.assertTrue(plainChest != null, "Control chest");
            ModConstants.LOGGER.info("[AUL Colonies test] Bell norm: founded village asks the player for 1 bell, plain village does not, stocked bell meets the norm");
            world.finish(helper);
            helper.succeed();
        }));
    }

    // --- работа строителя ---

    /** Колокол со склада вешается строителем у центра: твёрдая опора в 1–4 блоках, точка сбора появилась, предмет израсходован. */
    @GameTest(structure = ColonyArena.COLONY, maxTicks = TICKS + 100, skyAccess = true)
    public void builderHangsTheWarehouseBellNearTheCentreAndSpendsTheItem(GameTestHelper helper) {
        var world = world(helper, 32, 32, true);
        var level = helper.getLevel();
        var server = level.getServer();
        var reserved = new AtomicBoolean();
        var tookAt = new AtomicInteger(-1);
        var placedAt = new AtomicInteger(-1);
        var finished = new AtomicBoolean();
        for (int tick = 1; tick <= TICKS; tick++) {
            int now = tick;
            helper.runAtTickTime(tick, () -> ColonyArena.guard(helper, () -> {
                if (finished.get()) return;
                world.bootstrap().tick(server);
                var economy = world.bootstrap().economy(server).orElseThrow();
                if (economy.ledger(world.village().id()).reservedBy(RESERVE + world.builder().getUUID()) > 0) reserved.set(true);
                if (tookAt.get() < 0 && world.builder().getInventory().countItem(Items.BELL) > 0) tookAt.set(now);
                if (placedAt.get() < 0 && !bells(helper).isEmpty()) placedAt.set(now);
            }));
        }
        helper.succeedWhen(() -> ColonyArena.checked(helper, () -> {
            var bells = bells(helper);
            helper.assertTrue(placedAt.get() >= 0 && bells.size() == 1, "The bell is not hung: placed " + placedAt + ", taken " + tookAt + ", builder at "
                    + world.builder().blockPosition() + " " + ColonyArena.contents(world.builder().getInventory()) + ", chest " + ColonyArena.contents(world.chest()));
            var bell = bells.getFirst();
            var center = world.village().center();
            helper.assertTrue(Math.max(Math.abs(bell.getX() - center.x()), Math.abs(bell.getZ() - center.z())) <= 4
                            && level.getBlockState(bell.below()).isFaceSturdy(level, bell.below(), net.minecraft.core.Direction.UP),
                    "Within 4 blocks of the centre on a sturdy support: " + bell + " vs " + center);
            helper.assertTrue(level.getPoiManager().existsAtPosition(PoiTypes.MEETING, bell), "The vanilla meeting point exists at the bell");
            // Сверка: колокол был один, стал блоком.
            long items = ColonyArena.contents(world.chest()).getOrDefault("minecraft:bell", 0L) + world.builder().getInventory().countItem(Items.BELL)
                    + ColonyArena.dropped(helper).getOrDefault("minecraft:bell", 0L);
            helper.assertTrue(items == 0, "The bell item is spent, found " + items);
            helper.assertTrue(reserved.get() && tookAt.get() >= 0 && tookAt.get() <= placedAt.get(), "It was reserved and taken before placing: reserved " + reserved + ", taken " + tookAt);
            var economy = world.bootstrap().economy(server).orElseThrow();
            helper.assertTrue(economy.ledger(world.village().id()).reservedBy(RESERVE + world.builder().getUUID()) == 0, "The reservation is released");
            finished.set(true);
            ModConstants.LOGGER.info("[AUL Colonies test] Bell: taken from the warehouse at tick {}, hung at {} on tick {} ({} from the centre), item spent",
                    tookAt.get(), bell, placedAt.get(), Math.max(Math.abs(bell.getX() - center.x()), Math.abs(bell.getZ() - center.z())));
            world.finish(helper);
        }));
    }

    /** {@code mob_griefing=false} — пауза: колокол остаётся на складе, блока нет; после включения правила строитель вешает колокол. */
    @GameTest(structure = ColonyArena.COLONY, maxTicks = TICKS + 100, skyAccess = true)
    public void bellWaitsWithoutMobGriefingAndIsHungWhenItIsBack(GameTestHelper helper) {
        var world = world(helper, 32, 32, true);
        var level = helper.getLevel();
        var server = level.getServer();
        var rules = level.getGameRules();
        int pause = 500;
        var finished = new AtomicBoolean();
        for (int tick = 1; tick <= TICKS; tick++) {
            int now = tick;
            helper.runAtTickTime(tick, () -> ColonyArena.guard(helper, () -> {
                if (finished.get()) return;
                if (now <= pause) {
                    var previous = rules.get(GameRules.MOB_GRIEFING);
                    rules.set(GameRules.MOB_GRIEFING, false, server);
                    try {
                        world.bootstrap().tick(server);
                    } finally {
                        rules.set(GameRules.MOB_GRIEFING, previous, server);
                    }
                    helper.assertTrue(bells(helper).isEmpty() && ColonyArena.contents(world.chest()).getOrDefault("minecraft:bell", 0L) == 1
                                    && world.builder().getInventory().countItem(Items.BELL) == 0, "Nothing is moved while mobs may not grief, tick " + now);
                } else {
                    world.bootstrap().tick(server);
                }
            }));
        }
        helper.succeedWhen(() -> ColonyArena.checked(helper, () -> {
            helper.assertTrue(bells(helper).size() == 1 && ColonyArena.contents(world.chest()).getOrDefault("minecraft:bell", 0L) == 0
                            && world.builder().getInventory().countItem(Items.BELL) == 0,
                    "The bell is hung after the pause: " + bells(helper) + ", chest " + ColonyArena.contents(world.chest()));
            finished.set(true);
            ModConstants.LOGGER.info("[AUL Colonies test] Bell: paused for {} ticks without mob_griefing, then hung at {}", pause, bells(helper));
            world.finish(helper);
        }));
    }

    // --- окружение ---

    private record World(ModBootstrap bootstrap, ServerSession session, Village village, ChestBlockEntity chest, Villager builder) {
        void finish(GameTestHelper helper) {
            var level = helper.getLevel();
            var chunk = level.getChunkSource().getChunkNow(village.center().x() >> 4, village.center().z() >> 4);
            if (chunk != null) chunk.removeAttached(VillageFounding.FOUNDED);
            bootstrap.stop(level.getServer());
            ColonyArena.release(helper);
        }
    }

    /**
     * Основанное поселение с центром в {@code (x, z)}, колокола у центра нет; склад с колоколом (если {@code withBell}) и
     * закреплённый строитель с ИИ — только тогда, когда колокол нужно повесить.
     */
    private static World world(GameTestHelper helper, int x, int z, boolean withBell) {
        var level = helper.getLevel();
        var server = level.getServer();
        ColonyArena.daylight(helper, TICKS);
        if (withBell) ColonyArena.floor(helper, 64, 64, Blocks.GRASS_BLOCK);
        var config = ColonyArena.noQuotas();
        var bootstrap = new ModBootstrap(config, "1.0", "1.21.11", ignored -> new ServerSession(config));
        bootstrap.start(server);
        var session = bootstrap.session(server).orElseThrow();
        var village = ColonyArena.village(helper, x, z, RADIUS);
        session.villages().register(village);
        var chunk = level.getChunkSource().getChunkNow(village.center().x() >> 4, village.center().z() >> 4);
        helper.assertTrue(chunk != null, "The centre chunk must be loaded");
        chunk.setAttached(VillageFounding.FOUNDED, true);
        var chest = chest(helper, new World(bootstrap, session, village, null, null), village, new BlockPos(x + 4, ColonyArena.GROUND, z + 2));
        Villager builder = null;
        if (withBell) {
            chest.setItem(0, new ItemStack(Items.BELL));
            builder = ColonyArena.villager(helper, x - 2, z + 2, true);
            CitizenRoles.set(builder, Profession.BUILDER);
            CitizenRoles.setPinned(builder, true);
            CitizenRoles.setHome(builder, village.id());
        }
        return new World(bootstrap, session, village, chest, builder);
    }

    private static ChestBlockEntity chest(GameTestHelper helper, World world, Village village, BlockPos rel) {
        var level = helper.getLevel();
        helper.setBlock(rel, Blocks.CHEST);
        var pos = helper.absolutePos(rel);
        helper.assertTrue(SettlementContainers.register(level, village, world.session().warehouses(), pos).outcome().success(), "Chest must be registered");
        return (ChestBlockEntity) level.getBlockEntity(pos);
    }

    /** Блоки колокола в арене. */
    private static List<BlockPos> bells(GameTestHelper helper) {
        var level = helper.getLevel();
        var result = new ArrayList<BlockPos>();
        for (var pos : BlockPos.betweenClosed(helper.absolutePos(new BlockPos(0, ColonyArena.FLOOR, 0)), helper.absolutePos(new BlockPos(63, ColonyArena.GROUND + 3, 63)))) {
            if (level.getBlockState(pos).is(Blocks.BELL)) result.add(pos.immutable());
        }
        return result;
    }
}
