package net.aulcolonies;

import net.aulcolonies.citizen.CitizenRoles;
import net.aulcolonies.citizen.Profession;
import net.aulcolonies.core.ModConstants;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.contents.TranslatableContents;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Display;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.entity.EntityTypeTest;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.phys.AABB;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

/**
 * Роль, имя и тег жителя между выгрузкой чанка (write) и отдельной JVM (read) на dedicated server.
 * Включается только свойством aul.roleTagProbe, мир — одноразовый build/run/roleTagProbe.
 */
public final class RoleTagProcessProbe implements ModInitializer {
    private static final Path ORACLE = Path.of("role-tag-probe-oracle.txt");
    private static final String NAME = "Боб Лесной";
    private static final int X = 1608;
    private static final int Z = 1608;
    private String phase;
    private int tick, stage, stageStarted;
    private boolean finished;
    private UUID id;

    @Override
    public void onInitialize() {
        phase = System.getProperty("aul.roleTagProbe");
        if (phase == null) return;
        if (!phase.equals("write") && !phase.equals("read")) throw new IllegalArgumentException("Unknown role tag probe phase");
        ServerTickEvents.END_SERVER_TICK.register(this::tick);
    }

    private void tick(MinecraftServer server) {
        if (finished) return;
        tick++;
        var level = server.overworld();
        var chunk = new ChunkPos(new BlockPos(X, 0, Z));
        try {
            if (phase.equals("write")) write(server, level, chunk);
            else read(server, level, chunk);
            if (tick - stageStarted > 1200) throw new AssertionError("Timed out at stage " + stage);
        } catch (Exception | AssertionError e) {
            ModConstants.LOGGER.error("AUL_ROLE_TAG_PROBE_FAILED " + phase + " stage=" + stage, e);
            finished = true;
        } finally {
            if (finished) {
                level.setChunkForced(chunk.x, chunk.z, false);
                server.saveEverything(false, true, true);
                server.halt(false);
            }
        }
    }

    private void write(MinecraftServer server, ServerLevel level, ChunkPos chunk) throws Exception {
        if (stage == 0) {
            require(!Files.exists(ORACLE), "Probe must start in a disposable world");
            level.setChunkForced(chunk.x, chunk.z, true);
            level.getChunk(chunk.x, chunk.z);
            next(10);
        } else if (stage == 10) {
            // Новая сущность видна поиску по UUID только в чанке с загруженными и тикающими сущностями.
            if (!entitiesReady(level, chunk)) return;
            int y = level.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, X, Z);
            var villager = EntityType.VILLAGER.create(level, EntitySpawnReason.COMMAND);
            villager.snapTo(X + 0.5, y, Z + 0.5, 0, 0);
            villager.setNoAi(true);
            villager.setCustomName(Component.literal(NAME));
            villager.setPersistenceRequired();
            require(level.addFreshEntity(villager), "Villager must spawn");
            id = villager.getUUID();
            command(server, "aul citizen role " + id + " farmer");
            command(server, "aul citizen role " + id + " lumberjack");
            verify(level, Profession.LUMBERJACK, "before unload");
            level.setChunkForced(chunk.x, chunk.z, false);
            next(1);
        } else if (stage == 1) {
            // Ждём реальной выгрузки сущностей чанка без игроков и тикетов.
            if (level.getEntity(id) != null) return;
            require(labels(level).isEmpty(), "Label must unload together with its villager");
            ModConstants.LOGGER.info("AUL_ROLE_TAG_PROBE_UNLOADED tick={}", tick);
            level.setChunkForced(chunk.x, chunk.z, true);
            level.getChunk(chunk.x, chunk.z);
            next(2);
        } else if (stage == 2) {
            if (!(level.getEntity(id) instanceof Villager)) return;
            verify(level, Profession.LUMBERJACK, "after chunk reload");
            command(server, "aul citizen role " + id + " farmer");
            verify(level, Profession.FARMER, "after role change on reloaded chunk");
            Files.writeString(ORACLE, id.toString(), StandardCharsets.UTF_8);
            ModConstants.LOGGER.info("AUL_ROLE_TAG_PROBE_PASS write id={} tick={}", id, tick);
            finished = true;
        }
    }

    private void read(MinecraftServer server, ServerLevel level, ChunkPos chunk) throws Exception {
        if (stage == 0) {
            id = UUID.fromString(Files.readString(ORACLE, StandardCharsets.UTF_8).trim());
            level.setChunkForced(chunk.x, chunk.z, true);
            level.getChunk(chunk.x, chunk.z);
            next(1);
        } else if (stage == 1) {
            if (!(level.getEntity(id) instanceof Villager)) return;
            verify(level, Profession.FARMER, "after JVM restart");
            command(server, "aul citizen role " + id + " builder");
            verify(level, Profession.BUILDER, "after role change in the new JVM");
            ModConstants.LOGGER.info("AUL_ROLE_TAG_PROBE_PASS read id={} tick={}", id, tick);
            finished = true;
        }
    }

    private static boolean entitiesReady(ServerLevel level, ChunkPos chunk) {
        return level.areEntitiesLoaded(chunk.toLong()) && level.isPositionEntityTicking(chunk.getMiddleBlockPosition(64));
    }

    private void verify(ServerLevel level, Profession expected, String when) {
        var villager = (Villager) level.getEntity(id);
        require(villager != null && villager.isAlive(), "Villager must be loaded " + when);
        require(CitizenRoles.get(villager).orElse(null) == expected, "Role " + expected + " expected " + when + ", tags=" + villager.getTags());
        require(villager.getTags().stream().filter(tag -> tag.startsWith(CitizenRoles.ROLE_TAG_PREFIX)).count() == 1, "One role tag " + when);
        require(villager.hasCustomName() && NAME.equals(villager.getCustomName().getString()), "Name must survive " + when);
        var labels = labels(level);
        require(labels.size() == 1, "Exactly one label expected " + when + ", got " + labels.size());
        var label = labels.getFirst();
        require(label.getVehicle() == villager && villager.getPassengers().size() == 1, "Label must ride its villager " + when);
        var text = label.getText();
        require(text.getString().equals(NAME + "\n[" + expected.englishName() + "]"), "Label must show name and role " + when + ": " + text.getString());
        var role = text.getSiblings().getLast();
        require(role.getSiblings().stream().anyMatch(part -> part.getContents() instanceof TranslatableContents translatable
                && translatable.getKey().equals(expected.translationKey())), "Translatable label " + when + ": " + text);
        var color = role.getStyle().getColor();
        require(color != null && color.getValue() == expected.color(), "Role color " + when);
        ModConstants.LOGGER.info("AUL_ROLE_TAG_PROBE_VERIFIED {} role={} name={} labels=1 text={}", when, expected.id(),
                villager.getCustomName().getString(), text.getString().replace("\n", " | "));
    }

    private static java.util.List<Display.TextDisplay> labels(ServerLevel level) {
        return level.getEntities(EntityTypeTest.forClass(Display.TextDisplay.class),
                new AABB(X - 48, level.getMinY(), Z - 48, X + 48, level.getMaxY(), Z + 48),
                display -> display.getTags().contains(CitizenRoles.DISPLAY_MARKER));
    }

    private static void command(MinecraftServer server, String command) throws Exception {
        require(server.getCommands().getDispatcher().execute(command, server.createCommandSourceStack()) == 1, "Command failed: " + command);
    }

    private void next(int value) {
        stage = value;
        stageStarted = tick;
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
