package net.aulcolonies;

import net.aulcolonies.core.ModConstants;
import net.aulcolonies.village.*;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;

import java.util.Set;
import java.util.UUID;

/** Включается только явным JVM-свойством в test mod; не входит в production JAR. */
public final class PersistenceProcessProbe implements ModInitializer {
    private boolean completed;
    @Override
    public void onInitialize() {
        var phase = System.getProperty("aul.persistenceProbe");
        if (phase == null) return;
        if (!Set.of("write", "read", "mutate", "read-mutated", "protected").contains(phase)) {
            throw new IllegalArgumentException("Unknown persistence probe phase");
        }
        ServerTickEvents.END_SERVER_TICK.register(server -> {
            if (completed) return;
            completed = true;
            try {
                var session = AulColoniesMod.bootstrap().session(server).orElseThrow();
                var fixture = new Village(new VillageId(new UUID(55, 66)),
                        new VillageLocation("minecraft:the_nether", -120, 75, 30), 64,
                        Set.of(new UUID(77, 88)), VillageState.DORMANT, 456);
                if (phase.equals("protected")) {
                    require(!session.persistenceAvailable() && !session.villages().writable(), "Expected protected persistence");
                    boolean rejected = false;
                    try { session.villages().register(fixture); }
                    catch (IllegalStateException expected) { rejected = true; }
                    require(rejected, "Protected registry must reject mutation");
                } else {
                    require(session.persistenceAvailable(), "Persistence must be available");
                    if (phase.equals("write")) {
                        require(session.villages().villages().isEmpty(), "Probe must start in a disposable empty world");
                        session.villages().register(fixture);
                    } else {
                        var expected = phase.equals("read-mutated") ? fixture.withState(VillageState.ACTIVE) : fixture;
                        require(session.villages().villages().equals(java.util.List.of(expected)), "UUID and fields must survive process restart");
                    }
                    if (phase.equals("mutate")) session.villages().changeState(fixture.id(), VillageState.ACTIVE);
                }
                server.getCommands().getDispatcher().execute("aul status", server.createCommandSourceStack());
                server.saveEverything(false, true, true);
                if (!phase.equals("protected")) {
                    var file = server.getWorldPath(net.minecraft.world.level.storage.LevelResource.ROOT).resolve("data")
                            .resolve(net.aulcolonies.persistence.VillageSavedData.ID + ".dat");
                    var root = net.minecraft.nbt.NbtIo.readCompressed(file, net.minecraft.nbt.NbtAccounter.create(1_048_576));
                    var payload = root.getCompound("data").orElseThrow();
                    require(payload.getIntOr("schemaVersion", -1) == net.aulcolonies.persistence.VillageSnapshot.SCHEMA_VERSION
                            && payload.getList("warehousePlans").isPresent(), "Real saved file must use the current schema with warehouse plans");
                }
                ModConstants.LOGGER.info("AUL_PERSISTENCE_PROBE_PASS {}", phase);
            } catch (Exception | AssertionError e) {
                ModConstants.LOGGER.error("AUL_PERSISTENCE_PROBE_FAILED " + phase, e);
            } finally {
                server.halt(false);
            }
        });
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
