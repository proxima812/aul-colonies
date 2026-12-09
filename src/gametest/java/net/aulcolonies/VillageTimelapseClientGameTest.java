package net.aulcolonies;

import net.aulcolonies.citizen.CitizenRoles;
import net.aulcolonies.core.ModConstants;
import net.aulcolonies.integration.fabric.ConstructionSites;
import net.aulcolonies.village.VillageLocation;
import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.minecraft.core.BlockPos;
import net.minecraft.core.HolderSet;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.gamerules.GameRules;
import net.minecraft.world.phys.AABB;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Таймлапс естественной равнинной деревни под управлением настоящей сессии мода (конфиг по умолчанию,
 * автообнаружение включено). Камера-наблюдатель висит над деревней; каждые {@code aul.timelapseEvery} тиков —
 * снимок и строка состояния в screenshots/timelapse.txt. Запуск только явно: {@code -Daul.timelapse=run}
 * (Gradle: {@code -PclientGameTests=true -Ptimelapse=true runClientGameTest}). Ничего не проверяет — для осмотра.
 */
public final class VillageTimelapseClientGameTest implements FabricClientGameTest {
    private static final int RADIUS = 64;

    @Override public void runTest(ClientGameTestContext context) {
        if (!"run".equals(System.getProperty("aul.timelapse"))) return;
        int total = Integer.getInteger("aul.timelapseTicks", 24000);
        int every = Integer.getInteger("aul.timelapseEvery", 200);
        String seed = System.getProperty("aul.timelapseSeed", "12345");
        var log = Path.of("screenshots", "timelapse.txt");
        try (var world = context.worldBuilder().setUseConsistentSettings(false).adjustSettings(settings -> settings.setSeed(seed)).create()) {
            var center = new AtomicReference<BlockPos>();
            world.getServer().runOnServer(server -> {
                var level = server.overworld();
                var key = ResourceKey.create(Registries.STRUCTURE, Identifier.withDefaultNamespace("village_plains"));
                var structure = level.registryAccess().lookupOrThrow(Registries.STRUCTURE).getOrThrow(key);
                var found = level.getChunkSource().getGenerator().findNearestMapStructure(level, HolderSet.direct(List.of(structure)), BlockPos.ZERO, 200, false);
                if (found == null) throw new AssertionError("Plains village not found");
                var start = level.getChunk(found.getFirst().getX() >> 4, found.getFirst().getZ() >> 4).getStartForStructure(structure.value());
                if (start == null || !start.isValid()) throw new AssertionError("Plains village start missing");
                var c = start.getPieces().getFirst().getBoundingBox().getCenter();
                int margin = RADIUS + 16;
                for (int x = (c.getX() - margin) >> 4; x <= (c.getX() + margin) >> 4; x++)
                    for (int z = (c.getZ() - margin) >> 4; z <= (c.getZ() + margin) >> 4; z++) {
                        level.setChunkForced(x, z, true);
                        level.getChunk(x, z);
                    }
                center.set(c);
                // Постоянный полдень и ясная погода: ночные кадры были бы чёрными.
                var rules = level.getGameRules();
                rules.set(GameRules.ADVANCE_TIME, false, server);
                rules.set(GameRules.ADVANCE_WEATHER, false, server);
                level.setDayTime(6000);
                var player = server.getPlayerList().getPlayers().getFirst();
                player.setGameMode(GameType.SPECTATOR);
                // Обзор с юга под 45°: вся территория радиусом ~64 в кадре.
                player.connection.teleport(c.getX() + 0.5, c.getY() + 55, c.getZ() + 60.5, 180, 42);
                ModConstants.LOGGER.info("AUL_TIMELAPSE seed={} center={} ticks={} every={}", seed, c.toShortString(), total, every);
            });
            context.runOnClient(client -> client.options.hideGui = true);
            world.getClientWorld().waitForChunksRender();
            write(log, "# seed=" + seed + " center=" + center.get().toShortString() + " every=" + every + "\n", false);
            int frames = total / every;
            for (int frame = 0; frame <= frames; frame++) {
                if (frame > 0) context.waitTicks(every);
                int tick = frame * every, index = frame;
                var status = new AtomicReference<String>();
                world.getServer().runOnServer(server -> status.set(describe(server, center.get())));
                context.takeScreenshot(String.format("timelapse-%04d", index));
                write(log, index + "|" + tick + "|" + status.get() + "\n", true);
                if (frame % 10 == 0) ModConstants.LOGGER.info("AUL_TIMELAPSE frame={} tick={} {}", index, tick, status.get());
            }
        }
    }

    private static String describe(MinecraftServer server, BlockPos c) {
        var level = server.overworld();
        var session = AulColoniesMod.bootstrap().session(server).orElseThrow();
        var point = new VillageLocation(level.dimension().identifier().toString(), c.getX(), c.getY(), c.getZ());
        var village = session.villages().findContaining(point);
        var roles = new TreeMap<String, Integer>();
        var villagers = level.getEntitiesOfClass(Villager.class, new AABB(c).inflate(RADIUS, 48, RADIUS));
        for (var villager : villagers)
            for (var tag : villager.getTags())
                if (tag.startsWith(CitizenRoles.ROLE_TAG_PREFIX)) roles.merge(tag.substring(CitizenRoles.ROLE_TAG_PREFIX.length()), 1, Integer::sum);
        int active = 0, done = 0;
        for (var site : session.citizens().constructions().statuses(server)) {
            if (site.state() == ConstructionSites.State.ACTIVE) active++;
            else if (site.state() == ConstructionSites.State.DONE) done++;
        }
        return (village.isPresent() ? "village=" + village.get().state() : "village=none")
                + " villagers=" + villagers.size() + " roles=" + roles + " build_active=" + active + " build_done=" + done;
    }

    private static void write(Path file, String text, boolean append) {
        try {
            Files.createDirectories(file.getParent());
            Files.writeString(file, text, StandardCharsets.UTF_8, StandardOpenOption.CREATE,
                    append ? StandardOpenOption.APPEND : StandardOpenOption.TRUNCATE_EXISTING);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
