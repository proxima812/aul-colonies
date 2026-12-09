package net.aulcolonies;

import com.mojang.authlib.GameProfile;
import net.aulcolonies.citizen.CitizenRoles;
import net.aulcolonies.citizen.Profession;
import net.aulcolonies.core.ModConstants;
import net.aulcolonies.governance.Election;
import net.aulcolonies.integration.fabric.PlayerWork;
import net.aulcolonies.integration.fabric.VillageElections;
import net.aulcolonies.integration.fabric.VillageFounding;
import net.aulcolonies.integration.fabric.VillageReputation;
import net.aulcolonies.village.VillageId;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.network.Connection;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ClientInformation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.CommonListenerCookie;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.Marker;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.level.levelgen.Heightmap;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Настоящий перезапуск процесса сервера для состояния мода вне файла поселений: фаза {@code write} создаёт в одноразовом
 * мире жителя с тегами роли, закрепления, домашней деревни и переселения, метку постройки, вложения чанка (выборы
 * {@link VillageElections#TYPE}, метка основания {@link VillageFounding#FOUNDED}) и вложения игрока (репутация, заработок
 * на стройке), сохраняет мир и завершает процесс; фаза {@code read} в новом процессе находит всё это на диске. Включается
 * только свойством {@code -Daul.stateProbe}; в production JAR не входит.
 */
public final class StateProcessProbe implements ModInitializer {
    private static final VillageId VILLAGE = new VillageId(new UUID(101, 202));
    private static final UUID VILLAGER = new UUID(303, 404);
    private static final UUID MARKER = new UUID(505, 606);
    private static final UUID PLAYER = new UUID(707, 808);
    private static final int READ_WAIT_TICKS = 400;

    private int ticks;
    private boolean done;
    private ServerPlayer player;

    @Override
    public void onInitialize() {
        var phase = System.getProperty("aul.stateProbe");
        if (phase == null) return;
        if (!Set.of("write", "read").contains(phase)) throw new IllegalArgumentException("Unknown state probe phase");
        ServerTickEvents.END_SERVER_TICK.register(server -> {
            if (done) return;
            ticks++;
            try {
                if (phase.equals("write") ? write(server) : read(server)) finish(server, phase, null);
            } catch (Exception | AssertionError e) {
                finish(server, phase, e);
            }
        });
    }

    /** Тик 1 — создать состояние; тик 40 — сохранить и выйти. */
    private boolean write(MinecraftServer server) {
        var level = server.overworld();
        if (ticks == 1) {
            level.setChunkForced(0, 0, true);
            var chunk = level.getChunk(0, 0);
            int y = chunk.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, 8, 8) + 1;
            require(level.getEntity(VILLAGER) == null, "The probe must start in a disposable world");
            var villager = EntityType.VILLAGER.create(level, EntitySpawnReason.COMMAND);
            villager.setUUID(VILLAGER);
            villager.setPos(8.5, y, 8.5);
            villager.setNoAi(true);
            villager.setPersistenceRequired();
            CitizenRoles.set(villager, Profession.BUILDER);
            CitizenRoles.setPinned(villager, true);
            CitizenRoles.setHome(villager, VILLAGE);
            villager.addTag("aul_colonies.migrant." + VILLAGE.value());
            require(level.addFreshEntity(villager), "Villager added");
            var marker = EntityType.MARKER.create(level, EntitySpawnReason.COMMAND);
            marker.setUUID(MARKER);
            marker.setPos(4.5, y, 4.5);
            for (var tag : markerTags()) marker.addTag(tag);
            require(level.addFreshEntity(marker), "Marker added");
            chunk.setAttached(VillageElections.TYPE, election());
            chunk.setAttached(VillageFounding.FOUNDED, true);
            player = join(server);
            player.setAttached(VillageReputation.TYPE, Map.of(VILLAGE.value().toString(), 42));
            player.setAttached(PlayerWork.TYPE, Map.of(VILLAGE.value().toString(), 7));
            return false;
        }
        if (ticks < 40) return false;
        server.getPlayerList().remove(player);
        player = null;
        server.saveEverything(false, true, true);
        return true;
    }

    /** Ждёт загрузки сущностей чанка (асинхронно), затем сверяет всё записанное. */
    private boolean read(MinecraftServer server) {
        var level = server.overworld();
        var chunk = level.getChunkSource().getChunkNow(0, 0);
        var entity = level.getEntity(VILLAGER);
        var marker = level.getEntity(MARKER);
        if ((chunk == null || entity == null || marker == null) && ticks < READ_WAIT_TICKS) return false;
        require(chunk != null, "The forced chunk is loaded after the restart");
        require(entity instanceof Villager, "The villager survives the restart: " + entity);
        var villager = (Villager) entity;
        require(CitizenRoles.get(villager).equals(Optional.of(Profession.BUILDER)) && CitizenRoles.pinned(villager)
                        && CitizenRoles.home(villager).equals(Optional.of(VILLAGE)) && villager.getTags().contains("aul_colonies.migrant." + VILLAGE.value()),
                "Villager role, pin, home and migration tags survive: " + villager.getTags());
        require(marker instanceof Marker && marker.getTags().containsAll(markerTags()), "Building marker tags survive: " + (marker == null ? null : marker.getTags()));
        require(election().equals(chunk.getAttached(VillageElections.TYPE)), "Election data survives: " + chunk.getAttached(VillageElections.TYPE));
        require(Boolean.TRUE.equals(chunk.getAttached(VillageFounding.FOUNDED)), "Founding mark survives: " + chunk.getAttached(VillageFounding.FOUNDED));
        player = join(server);
        require(player.getAttachedOrElse(VillageReputation.TYPE, Map.of()).getOrDefault(VILLAGE.value().toString(), 0) == 42,
                "Reputation survives: " + player.getAttached(VillageReputation.TYPE));
        require(player.getAttachedOrElse(PlayerWork.TYPE, Map.of()).getOrDefault(VILLAGE.value().toString(), 0) == 7,
                "Construction wages survive: " + player.getAttached(PlayerWork.TYPE));
        server.getPlayerList().remove(player);
        player = null;
        return true;
    }

    private static List<String> markerTags() {
        return List.of("aul_colonies.building", "aul_colonies.building.village." + VILLAGE.value(),
                "aul_colonies.building.blueprint.aul_colonies:small_cottage", "aul_colonies.building.turns.1",
                "aul_colonies.building.owner." + PLAYER, "aul_colonies.building.paid.3");
    }

    private static VillageElections.Data election() {
        var candidate = new Election.Player(PLAYER, "Probe", 30);
        return new VillageElections.Data(3, 5, 2, Optional.of(candidate), Optional.of(VILLAGER), List.of(candidate), Map.of(PLAYER, VILLAGER));
    }

    /** Игрок входит на сервер, как мок-игрок Game Test: соединение поверх {@code EmbeddedChannel}; данные игрока читаются с диска. */
    private static ServerPlayer join(MinecraftServer server) {
        var profile = new GameProfile(PLAYER, "Probe");
        ServerLevel level = server.overworld();
        var joined = new ServerPlayer(server, level, profile, ClientInformation.createDefault());
        // Как при настоящем входе: данные игрока с диска читает этап конфигурации до placeNewPlayer.
        server.getPlayerList().loadPlayerData(new net.minecraft.server.players.NameAndId(profile)).ifPresent(tag -> joined.load(
                net.minecraft.world.level.storage.TagValueInput.create(net.minecraft.util.ProblemReporter.DISCARDING, server.registryAccess(), tag)));
        var connection = new Connection(PacketFlow.SERVERBOUND);
        new io.netty.channel.embedded.EmbeddedChannel(connection);
        server.getPlayerList().placeNewPlayer(connection, joined, CommonListenerCookie.createInitial(profile, false));
        return joined;
    }

    private void finish(MinecraftServer server, String phase, Throwable failure) {
        done = true;
        if (player != null) {
            try { server.getPlayerList().remove(player); } catch (RuntimeException ignored) {}
        }
        if (failure == null) ModConstants.LOGGER.info("AUL_STATE_PROBE_PASS {}", phase);
        else ModConstants.LOGGER.error("AUL_STATE_PROBE_FAILED " + phase, failure);
        server.halt(false);
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
