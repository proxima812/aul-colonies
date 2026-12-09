package net.aulcolonies;

import net.aulcolonies.citizen.CitizenRoles;
import net.aulcolonies.citizen.Profession;
import net.aulcolonies.construction.BlueprintLibrary;
import net.aulcolonies.construction.BlueprintPlacer;
import net.aulcolonies.construction.BlueprintTransform;
import net.aulcolonies.construction.ResolvedBlueprint;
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
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.ChestBlockEntity;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Ремонт дома по чертежу (2026-12-09): дом {@code small_cottage} стоит целиком, у точки установки — метка постройки
 * {@code aul_colonies.building} (как после достройки). План развития при достатке кроватей находит повреждённый дом и
 * начинает ремонт; строитель ставит только недостающие блоки из склада, переделки игрока (стекло вместо камня, сундук в
 * пустой клетке) не трогает. Дом, от которого осталось меньше половины, считается снесённым: метка снимается, ремонта нет.
 */
public final class BuildingRepairGameTest {
    private static final String COTTAGE = "aul_colonies:small_cottage";
    private static final int TICKS = 2000;
    private static final int RADIUS = 16;
    private static final BlockPos ORIGIN = new BlockPos(26, ColonyArena.GROUND, 26);

    /**
     * Пять клеток булыжника сломаны, шестая заменена стеклом, в пустую клетку дома поставлен сундук. Склад: 16 булыжника.
     * Ремонт ставит ровно пять булыжников на свои места; стекло и сундук остались; булыжника стало 16 − 5 (склад, строитель,
     * земля); стройка закрыта, метка дома одна.
     */
    @GameTest(structure = ColonyArena.COLONY, maxTicks = TICKS + 100, skyAccess = true)
    public void builderRestoresOnlyMissingBlocksAndKeepsPlayerChanges(GameTestHelper helper) {
        var level = helper.getLevel();
        var server = level.getServer();
        var scene = scene(helper);
        var cobble = cells(scene, Blocks.COBBLESTONE);
        helper.assertTrue(cobble.size() >= 8, "The cottage has cobblestone: " + cobble.size());
        var broken = cobble.subList(0, 5);
        var glass = cobble.get(5);
        for (var pos : broken) level.setBlockAndUpdate(pos, Blocks.AIR.defaultBlockState());
        level.setBlockAndUpdate(glass, Blocks.GLASS.defaultBlockState());
        var hollow = interiorAir(scene);
        level.setBlockAndUpdate(hollow, Blocks.CHEST.defaultBlockState());
        scene.chest().setItem(0, new ItemStack(Items.COBBLESTONE, 16));

        var startedAt = new AtomicInteger(-1);
        var doneAt = new AtomicInteger(-1);
        var detail = new ArrayList<String>();
        for (int tick = 1; tick <= TICKS; tick++) {
            int now = tick;
            helper.runAtTickTime(tick, () -> ColonyArena.guard(helper, () -> {
                if (doneAt.get() >= 0) return;
                scene.bootstrap().tick(server);
                if (now == 2) {
                    var plan = scene.bootstrap().development(server).orElseThrow().evaluate(server, scene.session(),
                            scene.bootstrap().economy(server).orElseThrow(), scene.village());
                    detail.add(plan.decision() + ": " + plan.detail());
                    helper.assertTrue(plan.detail().startsWith("ремонт: ремонт"), "The plan starts a repair: " + plan.decision() + " " + plan.detail());
                    startedAt.set(now);
                }
                var status = scene.session().citizens().constructions().status(level, scene.village().id());
                if (startedAt.get() >= 0 && (status.isEmpty() || status.get().state() == net.aulcolonies.integration.fabric.ConstructionSites.State.DONE)) doneAt.set(now);
            }));
        }
        helper.succeedWhen(() -> ColonyArena.checked(helper, () -> {
            helper.assertTrue(doneAt.get() >= 0, "Repair not finished: " + detail + ", status "
                    + scene.session().citizens().constructions().status(level, scene.village().id()) + ", builder at "
                    + helper.relativePos(scene.builder().blockPosition()) + ", carries " + ColonyArena.contents(scene.builder().getInventory()));
            for (var pos : broken) helper.assertTrue(level.getBlockState(pos).is(Blocks.COBBLESTONE), "Broken cell restored: " + helper.relativePos(pos));
            helper.assertTrue(level.getBlockState(glass).is(Blocks.GLASS), "The player's glass stays: " + level.getBlockState(glass));
            helper.assertTrue(level.getBlockState(hollow).is(Blocks.CHEST), "The player's chest stays: " + level.getBlockState(hollow));
            long left = ColonyArena.contents(scene.chest()).getOrDefault("minecraft:cobblestone", 0L)
                    + ColonyArena.contents(scene.builder().getInventory()).getOrDefault("minecraft:cobblestone", 0L)
                    + ColonyArena.dropped(helper).getOrDefault("minecraft:cobblestone", 0L);
            helper.assertTrue(left == 16 - broken.size(), "Exactly five cobblestones spent: " + left + " left of 16");
            helper.assertTrue(markers(scene).size() == 1, "One building marker: " + markers(scene).size());
            ModConstants.LOGGER.info("[AUL Colonies test] Repair: started at tick {}, done at tick {}, 5 cells restored, glass and chest kept, cobblestone {} of 16",
                    startedAt.get(), doneAt.get(), left);
            scene.finish(helper);
        }));
    }

    /** От дома осталось меньше половины (целы только кровати): дом снесён — метка снята, ремонт не начат. */
    @GameTest(structure = ColonyArena.COLONY, maxTicks = 100, skyAccess = true)
    public void aMostlyDemolishedHouseLosesItsMarkerAndIsNotRepaired(GameTestHelper helper) {
        var level = helper.getLevel();
        var server = level.getServer();
        var scene = scene(helper);
        var cottage = scene.cottage();
        for (var step : cottage.steps(BlueprintTransform.IDENTITY)) {
            var state = cottage.state(step.paletteIndex(), BlueprintTransform.IDENTITY);
            if (state.isAir() || state.is(Blocks.RED_BED) || state.is(Blocks.WHITE_BED)) continue;
            level.setBlock(BlueprintPlacer.worldPos(scene.origin(), step.target()), Blocks.AIR.defaultBlockState(), 2);
        }
        helper.runAtTickTime(5, () -> ColonyArena.checked(helper, () -> {
            var plan = scene.bootstrap().development(server).orElseThrow().evaluate(server, scene.session(),
                    scene.bootstrap().economy(server).orElseThrow(), scene.village());
            helper.assertTrue(!plan.detail().startsWith("ремонт"), "No repair of a demolished house: " + plan.decision() + " " + plan.detail());
            helper.assertTrue(markers(scene).isEmpty(), "The building marker is removed: " + markers(scene).size());
            helper.assertTrue(scene.session().citizens().constructions().status(level, scene.village().id()).isEmpty(), "No construction");
            helper.assertTrue(plan.decision() == net.aulcolonies.construction.HousingRule.Decision.ENOUGH_BEDS, "Beds are enough, so the repair rule ran: " + plan.decision());
            ModConstants.LOGGER.info("[AUL Colonies test] Demolished house: marker removed, plan {} '{}'", plan.decision(), plan.detail());
            scene.finish(helper);
            helper.succeed();
        }));
    }

    // --- вспомогательное ---

    private record Scene(ModBootstrap bootstrap, ServerSession session, Village village, ResolvedBlueprint cottage, BlockPos origin,
                         ChestBlockEntity chest, Villager builder) {
        void finish(GameTestHelper helper) {
            for (var marker : markers(this)) marker.discard();
            bootstrap.stop(helper.getLevel().getServer());
            ColonyArena.release(helper);
        }
    }

    /** Деревня с целым домом и меткой постройки, склад у края и закреплённый строитель (ИИ — после первого обхода жителей). */
    private static Scene scene(GameTestHelper helper) {
        var level = helper.getLevel();
        var server = level.getServer();
        ColonyArena.daylight(helper, TICKS);
        ColonyArena.floor(helper, 64, 64, Blocks.GRASS_BLOCK);
        var config = ColonyArena.noQuotas();
        var bootstrap = new ModBootstrap(config, "1.0", "1.21.11", ignored -> new ServerSession(config));
        bootstrap.start(server);
        var session = bootstrap.session(server).orElseThrow();
        var village = ColonyArena.village(helper, 32, 32, RADIUS);
        session.villages().register(village);
        var cottage = BlueprintLibrary.load(server.getResourceManager()).blueprints().get(COTTAGE);
        helper.assertTrue(cottage != null, "The cottage blueprint is loaded");
        var origin = helper.absolutePos(ORIGIN);
        BlueprintPlacer.place(level, origin, cottage, BlueprintTransform.IDENTITY);
        var marker = EntityType.MARKER.create(level, EntitySpawnReason.TRIGGERED);
        marker.setPos(origin.getX() + 0.5, origin.getY(), origin.getZ() + 0.5);
        marker.addTag("aul_colonies.building");
        marker.addTag("aul_colonies.building.village." + village.id().value());
        marker.addTag("aul_colonies.building.blueprint." + COTTAGE);
        marker.addTag("aul_colonies.building.turns.0");
        level.addFreshEntity(marker);
        var chestRel = new BlockPos(40, ColonyArena.GROUND, 32);
        helper.setBlock(chestRel, Blocks.CHEST);
        var chestPos = helper.absolutePos(chestRel);
        helper.assertTrue(SettlementContainers.register(level, village, session.warehouses(), chestPos).outcome().success(), "Chest must be registered");
        var builder = ColonyArena.villager(helper, 36, 34, false);
        CitizenRoles.set(builder, Profession.BUILDER);
        CitizenRoles.setPinned(builder, true);
        CitizenRoles.setHome(builder, village.id());
        // ИИ — после первого обхода жителей (тик 40), чтобы строитель не ушёл с территории раньше.
        helper.runAtTickTime(41, () -> builder.setNoAi(false));
        return new Scene(bootstrap, session, village, cottage, origin, (ChestBlockEntity) level.getBlockEntity(chestPos), builder);
    }

    /** Клетки дома, где по чертежу стоит этот блок (абсолютные позиции). */
    private static List<BlockPos> cells(Scene scene, net.minecraft.world.level.block.Block block) {
        var result = new ArrayList<BlockPos>();
        for (var step : scene.cottage().steps(BlueprintTransform.IDENTITY)) {
            if (scene.cottage().state(step.paletteIndex(), BlueprintTransform.IDENTITY).is(block)) {
                result.add(BlueprintPlacer.worldPos(scene.origin(), step.target()));
            }
        }
        return result;
    }

    /** Пустая по чертежу клетка внутри дома на уровне над полом. */
    private static BlockPos interiorAir(Scene scene) {
        for (var step : scene.cottage().steps(BlueprintTransform.IDENTITY)) {
            var target = step.target();
            if (target.y() == 1 && target.x() > 1 && target.x() < 5 && target.z() > 1 && target.z() < 5
                    && scene.cottage().state(step.paletteIndex(), BlueprintTransform.IDENTITY).isAir()) {
                var pos = BlueprintPlacer.worldPos(scene.origin(), target);
                if (scene.builder().level().getBlockState(pos).isAir()) return pos;
            }
        }
        throw new IllegalStateException("No interior air cell in the cottage");
    }

    private static List<Marker> markers(Scene scene) {
        var level = (net.minecraft.server.level.ServerLevel) scene.builder().level();
        var box = new net.minecraft.world.phys.AABB(scene.origin()).inflate(2);
        return level.getEntitiesOfClass(Marker.class, box, marker -> marker.getTags().contains("aul_colonies.building.village." + scene.village().id().value()));
    }
}
