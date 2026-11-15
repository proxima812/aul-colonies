package net.aulcolonies;

import net.aulcolonies.core.ModConstants;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.core.BlockPos;
import net.minecraft.tags.StructureTags;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.server.level.ServerLevel;
import net.aulcolonies.village.VillageState;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** Только test mod: намеренно генерирует/загружает чанки одноразового естественного мира. */
public final class NaturalVillageProbe implements ModInitializer {
    private int tick;
    private BlockPos target;
    private final List<ChunkPos> forced = new ArrayList<>();
    private boolean finished;
    private int reloadStage;
    private int stageStarted;

    @Override public void onInitialize() {
        var phase = System.getProperty("aul.naturalProbe");
        if (phase == null) return;
        if (!phase.equals("discover") && !phase.equals("reload")) throw new IllegalArgumentException("Unknown natural probe phase");
        ServerTickEvents.END_SERVER_TICK.register(server -> {
            if (finished) return;
            tick++;
            try {
                var level = server.overworld();
                var session = AulColoniesMod.bootstrap().session(server).orElseThrow();
                if (!session.persistenceAvailable() || !session.discovery().enabled()) throw new AssertionError("Discovery and persistence must be enabled");
                if (phase.equals("reload")) {
                    var expected = UUID.fromString(System.getProperty("aul.expectedVillage"));
                    if (session.villages().villages().size() != 1 || session.villages().villages().stream().noneMatch(v -> v.id().value().equals(expected))) {
                        throw new AssertionError("Natural village UUID/count changed across process restart");
                    }
                    var village = session.villages().villages().getFirst();
                    if (tick == 1) {
                        target = new BlockPos(village.center().x(), village.center().y(), village.center().z());
                        forceArea(level, target);
                    }
                    if (reloadStage == 0 && tick >= 400) {
                        if (village.state() != VillageState.ACTIVE) throw new AssertionError("Loaded natural center must be ACTIVE");
                        releaseArea(level);
                        reloadStage = 1;
                        stageStarted = tick;
                        ModConstants.LOGGER.info("AUL_NATURAL_PROBE_RELEASED uuid={} tick={}", expected, tick);
                    } else if (reloadStage == 1 && level.getChunkSource().getChunkNow(target.getX() >> 4, target.getZ() >> 4) == null) {
                        if (village.state() != VillageState.DORMANT) throw new AssertionError("Actually unloaded natural center must be DORMANT");
                        ModConstants.LOGGER.info("AUL_NATURAL_PROBE_UNLOADED uuid={} tick={}", expected, tick);
                        forceArea(level, target);
                        reloadStage = 2;
                        stageStarted = tick;
                    } else if (reloadStage == 2 && tick - stageStarted >= 400) {
                        if (village.state() != VillageState.ACTIVE) throw new AssertionError("Reloaded natural center must be ACTIVE");
                        ModConstants.LOGGER.info("AUL_NATURAL_PROBE_PASS reload uuid={} tick={}", expected, tick);
                        finished = true;
                    }
                    if (tick % 200 == 0) ModConstants.LOGGER.info("AUL_NATURAL_PROBE_RECHECK stage={} tick={} villages={}", reloadStage, tick, session.villages().villages().size());
                    if (tick >= 1600) throw new AssertionError("Natural unload/reload did not finish within 1600 ticks");
                } else {
                    if (tick == 1) {
                        if (!session.villages().villages().isEmpty()) throw new AssertionError("Discover probe requires a fresh disposable world");
                        target = level.findNearestMapStructure(StructureTags.VILLAGE, BlockPos.ZERO, 100, false);
                        if (target == null) throw new AssertionError("No vanilla village found for this seed");
                        ModConstants.LOGGER.info("AUL_NATURAL_PROBE_TARGET {}", target);
                        forceArea(level, target);
                    }
                    if (!session.villages().villages().isEmpty()) {
                        if (session.villages().villages().size() != 1) throw new AssertionError("One natural village produced duplicate records");
                        var village = session.villages().villages().getFirst();
                        ModConstants.LOGGER.info("AUL_NATURAL_PROBE_PASS discover uuid={} center={} residents={} tick={}",
                                village.id().value(), village.center(), village.citizens().size(), tick);
                        finished = true;
                    } else if (tick % 200 == 0) {
                        ModConstants.LOGGER.info("AUL_NATURAL_PROBE_WAIT tick={} loaded={} queue={} target={}", tick,
                                level.getChunkSource().getLoadedChunksCount(), session.discovery().queuedChunks(), target);
                    }
                    if (tick >= 1200) throw new AssertionError("Natural discovery did not complete within 1200 server ticks");
                }
                if (finished) {
                    server.getCommands().getDispatcher().execute("aul villages", server.createCommandSourceStack());
                    releaseArea(level);
                    server.saveEverything(false, true, true);
                    server.halt(false);
                }
            } catch (Exception | AssertionError e) {
                ModConstants.LOGGER.error("AUL_NATURAL_PROBE_FAILED " + phase, e);
                finished = true;
                releaseArea(server.overworld());
                server.halt(false);
            }
        });
    }

    private void forceArea(ServerLevel level, BlockPos target) {
        var center = new ChunkPos(target);
        for (int x = center.x - 3; x <= center.x + 3; x++) for (int z = center.z - 3; z <= center.z + 3; z++) {
            level.setChunkForced(x, z, true);
            forced.add(new ChunkPos(x, z));
            level.getChunk(x, z);
        }
    }

    private void releaseArea(ServerLevel level) {
        for (var chunk : forced) level.setChunkForced(chunk.x, chunk.z, false);
        forced.clear();
    }
}
