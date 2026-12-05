package net.aulcolonies;

import net.aulcolonies.config.AulConfig;
import net.aulcolonies.integration.fabric.VillageDiscovery;
import net.aulcolonies.village.*;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.level.block.BedBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.properties.BedPart;

import java.util.ArrayList;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

public final class VillageDiscoveryGameTest {
    @GameTest(maxTicks = 380)
    public void evidenceLimitsDeduplicationAndAvailability(GameTestHelper helper) {
        var level = helper.getLevel();
        var server = level.getServer();
        var manager = new VillageManager();
        var defaults = AulConfig.defaults();
        var config = new AulConfig(1, defaults.general(), new AulConfig.Villages(true, 1, 20, 8, 2, 2),
                defaults.citizens(), defaults.economy(), defaults.construction());
        var discovery = new VillageDiscovery(config, manager);
        var center = helper.absolutePos(new BlockPos(2, 1, 1));
        var chunk = level.getChunkAt(center);
        var reference = VillageDiscovery.ChunkRef.of(level, chunk);
        discovery.loaded(reference); discovery.loaded(reference);
        helper.assertTrue(discovery.queuedChunks() == 1, "Repeated chunk events must be deduplicated");
        // Несуществующий сосед не должен быть загружен даже при попытке обработки очереди.
        discovery.loaded(new VillageDiscovery.ChunkRef(level.dimension(), reference.x() + 10000, reference.z() + 10000));
        var limitedManager = new VillageManager();
        limitedManager.register(new Village(VillageId.create(), new VillageLocation(level.dimension().identifier().toString(),
                center.getX() + 1000, center.getY(), center.getZ()), 16, Set.of(), VillageState.ACTIVE, 0));
        var limited = new VillageDiscovery(config, limitedManager);
        limited.loaded(reference);
        var disabledManager = new VillageManager();
        var disabledConfig = new AulConfig(1, new AulConfig.General(false, false), config.villages(),
                defaults.citizens(), defaults.economy(), defaults.construction());
        var disabled = new VillageDiscovery(disabledConfig, disabledManager);
        disabled.loaded(reference);
        var noAutoManager = new VillageManager();
        var noAutoConfig = new AulConfig(1, defaults.general(), new AulConfig.Villages(false, 1, 20, 8, 2, 2),
                defaults.citizens(), defaults.economy(), defaults.construction());
        var noAuto = new VillageDiscovery(noAutoConfig, noAutoManager);
        noAuto.loaded(reference);
        var protectedDiscovery = new VillageDiscovery(config, new VillageManager(() -> {}, false));
        protectedDiscovery.loaded(reference);
        for (int x = 0; x < 8; x++) for (int z = 0; z < 8; z++) helper.setBlock(new BlockPos(x, 0, z), Blocks.STONE);
        helper.setBlock(new BlockPos(2, 1, 1), Blocks.BELL);
        var temporaryChests = new ArrayList<BlockPos>();
        int chests = 0;
        for (int y = 3; chests < 300; y++) for (int x = 0; x < 8 && chests < 300; x++) for (int z = 0; z < 8 && chests < 300; z++) {
            var position = helper.absolutePos(new BlockPos(x, y, z));
            if ((position.getX() >> 4) == reference.x() && (position.getZ() >> 4) == reference.z()) {
                level.setBlock(position, Blocks.CHEST.defaultBlockState(), Block.UPDATE_CLIENTS);
                temporaryChests.add(position);
                chests++;
            }
        }
        helper.assertTrue(chunk.getBlockEntities().size() > 256, "Create a dense block entity map before mutation");
        var firstResident = new AtomicReference<net.minecraft.world.entity.npc.villager.Villager>();
        var secondResident = new AtomicReference<net.minecraft.world.entity.npc.villager.Villager>();
        var savedId = new AtomicReference<VillageId>();
        for (int tick = 1; tick <= 350; tick++) {
            helper.runAtTickTime(tick, () -> {
                int loaded = level.getChunkSource().getLoadedChunksCount();
                discovery.tick(server); limited.tick(server); disabled.tick(server); noAuto.tick(server); protectedDiscovery.tick(server);
                helper.assertTrue(level.getChunkSource().getLoadedChunksCount() == loaded, "Discovery must not synchronously load a chunk");
            });
        }
        helper.runAtTickTime(3, () -> {
            for (var position : temporaryChests) level.setBlock(position, Blocks.AIR.defaultBlockState(), Block.UPDATE_CLIENTS);
            helper.assertTrue(chunk.getBlockEntities().size() < 64, "Remove the dense fixture between discovery steps");
        });
        helper.runAtTickTime(29, () -> helper.assertTrue(manager.villages().isEmpty(), "Bell alone must not create a village"));
        helper.runAtTickTime(30, () -> {
            bed(helper, 4);
            firstResident.set(helper.spawn(EntityType.VILLAGER, new BlockPos(3, 1, 2)));
            firstResident.get().setNoAi(true);
        });
        helper.runAtTickTime(74, () -> helper.assertTrue(manager.villages().isEmpty(), "One resident is below threshold"));
        helper.runAtTickTime(75, () -> {
            secondResident.set(helper.spawn(EntityType.VILLAGER, new BlockPos(5, 1, 2)));
            secondResident.get().setNoAi(true);
        });
        helper.runAtTickTime(119, () -> helper.assertTrue(manager.villages().isEmpty(), "One bed is below threshold"));
        helper.runAtTickTime(120, () -> bed(helper, 6));
        helper.runAtTickTime(201, () -> {
            helper.assertTrue(manager.villages().size() == 1, "Bell, residents and real bed POIs must be discovered");
            savedId.set(manager.villages().getFirst().id());
            helper.assertTrue(manager.villages().getFirst().citizens().containsAll(Set.of(firstResident.get().getUUID(), secondResident.get().getUUID())),
                    "Initial resident UUIDs must be recorded");
            helper.setBlock(new BlockPos(6, 1, 1), Blocks.BELL);
        });
        helper.runAtTickTime(260, () -> {
            helper.assertTrue(manager.villages().size() == 1 && manager.find(savedId.get()).isPresent(), "Nearby/repeated bells must reuse UUID");
            discovery.unloaded(reference);
            helper.assertTrue(manager.find(savedId.get()).orElseThrow().state() == VillageState.DORMANT, "Unload event must mark center dormant");
            discovery.loaded(reference);
            helper.setBlock(new BlockPos(2, 1, 1), Blocks.AIR);
        });
        helper.runAtTickTime(310, () -> {
            helper.assertTrue(manager.find(savedId.get()).orElseThrow().state() == VillageState.ACTIVE, "Loaded center must become active without deleting a broken bell record");
            firstResident.get().discard(); secondResident.get().discard();
        });
        helper.runAtTickTime(351, () -> {
            helper.assertTrue(manager.villages().size() == 1 && manager.find(savedId.get()).isPresent(), "Missing residents must not automatically delete a village");
            helper.assertTrue(limitedManager.villages().size() == 1, "Dimension limit must prevent registration");
            helper.assertTrue(disabledManager.villages().isEmpty() && noAutoManager.villages().isEmpty(), "Disabled flags must prevent discovery");
            helper.succeed();
        });
    }

    private static void bed(GameTestHelper helper, int x) {
        var state = Blocks.RED_BED.defaultBlockState().setValue(BedBlock.FACING, Direction.SOUTH);
        helper.getLevel().setBlock(helper.absolutePos(new BlockPos(x, 1, 3)), state.setValue(BedBlock.PART, BedPart.FOOT), Block.UPDATE_CLIENTS);
        helper.getLevel().setBlock(helper.absolutePos(new BlockPos(x, 1, 4)), state.setValue(BedBlock.PART, BedPart.HEAD), Block.UPDATE_CLIENTS);
    }
}
