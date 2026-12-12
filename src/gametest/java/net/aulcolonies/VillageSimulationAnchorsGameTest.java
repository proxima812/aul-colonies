package net.aulcolonies;

import net.aulcolonies.config.AulConfig;
import net.aulcolonies.integration.fabric.VillageSimulationAnchors;
import net.aulcolonies.village.*;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.TicketStorage;

import java.util.ArrayList;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

/** Тикеты удержания ставятся только на загруженную область, соблюдают бюджет и снимаются при освобождении. */
public final class VillageSimulationAnchorsGameTest {
    private static final int RADIUS = 2; // tickingRadiusChunks=0 → тикет радиуса 2, FULL-область 5×5.

    @GameTest(maxTicks = 600)
    public void ticketsFollowBudgetAndRelease(GameTestHelper helper) {
        var level = helper.getLevel();
        var server = level.getServer();
        var origin = new ChunkPos(helper.absolutePos(new BlockPos(1, 1, 1)));
        String dimension = level.dimension().identifier().toString();
        int baseX = origin.getMinBlockX(), baseZ = origin.getMinBlockZ(), y = helper.absolutePos(BlockPos.ZERO).getY();
        var manager = new VillageManager();
        var oldest = village(1, dimension, baseX + 2, y, baseZ + 2, VillageState.ACTIVE, 0);
        var sameChunk = village(2, dimension, baseX + 3, y, baseZ + 3, VillageState.ACTIVE, 5);
        var dormant = village(3, dimension, baseX + 4, y, baseZ + 4, VillageState.ABANDONED, 0);
        var far = new ChunkPos(origin.x + 2000, origin.z);
        var unloaded = village(4, dimension, far.getMinBlockX(), y, far.getMinBlockZ(), VillageState.ACTIVE, 0);
        for (var village : new Village[]{oldest, sameChunk, dormant, unloaded}) manager.register(village);
        helper.assertTrue(level.getChunkSource().getChunkNow(far.x, far.z) == null, "Far village chunk must start unloaded");

        var forced = new ArrayList<ChunkPos>();
        var phase = new AtomicInteger();
        var shared = new VillageSimulationAnchors[1];
        helper.runAtTickTime(1, () -> {
            var disabled = new VillageSimulationAnchors(config(false, 4));
            helper.assertTrue(disabled.update(server, manager).held().isEmpty() && tickets(level, origin) == 0,
                    "Disabled option must not place tickets");
            for (int dx = -RADIUS; dx <= RADIUS; dx++) for (int dz = -RADIUS; dz <= RADIUS; dz++) {
                var position = new ChunkPos(origin.x + dx, origin.z + dz);
                if (!level.getForceLoadedChunks().contains(position.toLong())) {
                    level.setChunkForced(position.x, position.z, true);
                    forced.add(position);
                }
            }
        });
        for (int tick = 2; tick < 560; tick++) {
            final int now = tick;
            helper.runAtTickTime(tick, () -> {
                if (phase.get() == 0 && areaLoaded(level, origin)) {
                    var limited = new VillageSimulationAnchors(config(true, 1));
                    var plan = limited.update(server, manager);
                    helper.assertTrue(plan.held().keySet().equals(Set.of(oldest.id())), "Village budget keeps only the oldest loaded ACTIVE village: " + plan.held());
                    helper.assertTrue(tickets(level, origin) == 1, "One ticket must cover the anchor chunk");
                    helper.assertTrue(tickets(level, far) == 0 && level.getChunkSource().getChunkNow(far.x, far.z) == null,
                            "Unloaded village must not be ticketed or generated");
                    var type = VillageSimulationAnchors.TICKET_TYPE;
                    helper.assertTrue(type.doesLoad() && type.doesSimulate() && type.shouldKeepDimensionActive() && !type.persist()
                            && !type.hasTimeout(), "Ticket flags: load, simulate, keep dimension active, not persisted");
                    limited.releaseAll(server);
                    helper.assertTrue(limited.held().isEmpty() && tickets(level, origin) == 0, "releaseAll must remove the ticket");

                    shared[0] = new VillageSimulationAnchors(config(true, 4));
                    plan = shared[0].update(server, manager);
                    helper.assertTrue(plan.held().keySet().equals(Set.of(oldest.id(), sameChunk.id())) && plan.added().size() == 1,
                            "Two villages in one chunk share one anchor: " + plan.held());
                    helper.assertTrue(tickets(level, origin) == 1, "Shared anchor must produce a single ticket");
                    for (var position : forced) level.setChunkForced(position.x, position.z, false);
                    phase.set(now);
                } else if (phase.get() > 0 && now == phase.get() + 40) {
                    var center = new BlockPos(baseX + 2, y, baseZ + 2);
                    helper.assertTrue(level.getChunkSource().getChunkNow(origin.x, origin.z) != null && level.isPositionEntityTicking(center),
                            "Anchor chunk must stay loaded and entity-ticking without forced chunks");
                    manager.changeState(oldest.id(), VillageState.ABANDONED);
                    var plan = shared[0].update(server, manager);
                    helper.assertTrue(plan.held().keySet().equals(Set.of(sameChunk.id())) && plan.removed().isEmpty() && tickets(level, origin) == 1,
                            "Remaining village keeps the shared ticket");
                    manager.changeState(sameChunk.id(), VillageState.ABANDONED);
                    plan = shared[0].update(server, manager);
                    helper.assertTrue(plan.held().isEmpty() && plan.removed().size() == 1 && tickets(level, origin) == 0,
                            "Last abandoned village must remove the ticket");
                    helper.assertTrue(level.getChunkSource().getChunkNow(far.x, far.z) == null, "Far chunk must stay unloaded");
                    helper.succeed();
                }
            });
        }
    }

    private static AulConfig config(boolean enabled, int maxVillages) {
        var defaults = AulConfig.defaults();
        return new AulConfig(AulConfig.SCHEMA_VERSION, defaults.general(), defaults.villages(), defaults.citizens(),
                defaults.economy(), defaults.construction(), defaults.worldGeneration(),
                new AulConfig.Simulation(enabled, maxVillages, 0, 25));
    }

    private static Village village(int id, String dimension, int x, int y, int z, VillageState state, long created) {
        return new Village(new VillageId(new UUID(0x51A, id)), new VillageLocation(dimension, x, y, z), 32, Set.of(), state, created);
    }

    private static boolean areaLoaded(ServerLevel level, ChunkPos origin) {
        for (int dx = -RADIUS; dx <= RADIUS; dx++) for (int dz = -RADIUS; dz <= RADIUS; dz++) {
            if (level.getChunkSource().getChunkNow(origin.x + dx, origin.z + dz) == null) return false;
        }
        return true;
    }

    private static long tickets(ServerLevel level, ChunkPos position) {
        return level.getDataStorage().computeIfAbsent(TicketStorage.TYPE).getTickets(position.toLong()).stream()
                .filter(ticket -> ticket.getType() == VillageSimulationAnchors.TICKET_TYPE).count();
    }
}
