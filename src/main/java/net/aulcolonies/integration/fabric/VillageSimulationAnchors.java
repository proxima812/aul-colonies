package net.aulcolonies.integration.fabric;

import net.aulcolonies.config.AulConfig;
import net.aulcolonies.core.ModBootstrap;
import net.aulcolonies.core.ModConstants;
import net.aulcolonies.village.SimulationAnchorPlanner;
import net.aulcolonies.village.SimulationAnchorPlanner.Anchor;
import net.aulcolonies.village.VillageId;
import net.aulcolonies.village.VillageManager;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.dedicated.DedicatedServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.level.ChunkPos;

import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Удерживает области ACTIVE-поселений собственными непостоянными тикетами (не сохраняются в мир).
 * Тикет ставится только на уже загруженную область, поэтому не порождает генерацию новых чанков.
 * Пауза пустого выделенного сервера останавливает весь тик сервера; мод её не переопределяет.
 */
public final class VillageSimulationAnchors {
    public static final int UPDATE_INTERVAL_TICKS = 100;
    /** Загрузка + симуляция + удержание измерения активным; без FLAG_PERSIST и без таймаута. */
    public static final TicketType TICKET_TYPE = Registry.register(BuiltInRegistries.TICKET_TYPE,
            Identifier.fromNamespaceAndPath(ModConstants.MOD_ID, "village_simulation"),
            new TicketType(TicketType.NO_TIMEOUT,
                    TicketType.FLAG_LOADING | TicketType.FLAG_SIMULATION | TicketType.FLAG_KEEP_DIMENSION_ACTIVE));

    private final AulConfig.Simulation config;
    private final boolean enabled;
    private Map<VillageId, Anchor> held = Map.of();
    private int ticks;

    public VillageSimulationAnchors(AulConfig config) {
        this.config = Objects.requireNonNull(config, "config").simulation();
        this.enabled = config.general().enabled() && this.config.keepActiveVillagesLoaded();
    }

    /** Подключает контроллер к жизненному циклу; вызывается в onInitialize до заморозки реестров. */
    public static void register(ModBootstrap bootstrap) {
        var controllers = new IdentityHashMap<MinecraftServer, VillageSimulationAnchors>();
        ServerLifecycleEvents.SERVER_STARTED.register(server -> {
            var controller = new VillageSimulationAnchors(bootstrap.config());
            controllers.put(server, controller);
            controller.logStartup(server);
        });
        ServerLifecycleEvents.SERVER_STOPPING.register(server -> {
            var controller = controllers.remove(server);
            if (controller != null) controller.releaseAll(server);
        });
        ServerTickEvents.END_SERVER_TICK.register(server -> {
            var controller = controllers.get(server);
            if (controller != null) bootstrap.session(server).ifPresent(session -> controller.tick(server, session.villages()));
        });
    }

    public boolean enabled() { return enabled; }
    public Map<VillageId, Anchor> held() { return held; }

    public void tick(MinecraftServer server, VillageManager villages) {
        if (!enabled || ++ticks < UPDATE_INTERVAL_TICKS) return;
        ticks = 0;
        update(server, villages);
    }

    /** Немедленный пересчёт: ставит тикеты новым якорям и снимает освобождённые. */
    public SimulationAnchorPlanner.Plan update(MinecraftServer server, VillageManager villages) {
        var budget = enabled ? new SimulationAnchorPlanner.Budget(config.maxLoadedVillages(), config.maxLoadedChunks(), config.chunksPerAnchor())
                : new SimulationAnchorPlanner.Budget(0, 0, config.chunksPerAnchor());
        var plan = SimulationAnchorPlanner.plan(villages.villages(), held, budget, anchor -> areaLoaded(server, anchor));
        for (var anchor : plan.removed()) changeTicket(server, anchor, false);
        for (var anchor : plan.added()) changeTicket(server, anchor, true);
        held = new LinkedHashMap<>(plan.held());
        if (!plan.added().isEmpty() || !plan.removed().isEmpty()) {
            ModConstants.LOGGER.info("[AUL Colonies] Village simulation anchors: villages={}, areas={}, added={}, removed={}",
                    held.size(), plan.anchors().size(), plan.added().size(), plan.removed().size());
        }
        return plan;
    }

    /** Снимает все тикеты контроллера (остановка сервера или отключение). */
    public void releaseAll(MinecraftServer server) {
        for (var anchor : Set.copyOf(held.values())) changeTicket(server, anchor, false);
        held = Map.of();
    }

    private void logStartup(MinecraftServer server) {
        if (!enabled) return;
        int chunks = config.chunksPerAnchor();
        if (chunks > config.maxLoadedChunks()) {
            ModConstants.LOGGER.warn("[AUL Colonies] simulation.maxLoadedChunks={} is below one village area ({} chunks); no village will be kept loaded",
                    config.maxLoadedChunks(), chunks);
        }
        if (server instanceof DedicatedServer dedicated && dedicated.pauseWhenEmptySeconds() > 0) {
            ModConstants.LOGGER.warn("[AUL Colonies] pause-when-empty-seconds={} pauses the whole server without players; "
                    + "kept village areas do not tick while paused. Set it to 0 in server.properties to simulate without players.",
                    dedicated.pauseWhenEmptySeconds());
        }
    }

    /** Вся FULL-область тикета уже загружена: тикет только удерживает существующее, ничего не генерирует. */
    private boolean areaLoaded(MinecraftServer server, Anchor anchor) {
        var level = level(server, anchor);
        if (level == null) return false;
        int radius = config.ticketRadius();
        var chunks = level.getChunkSource();
        for (int dx = -radius; dx <= radius; dx++) for (int dz = -radius; dz <= radius; dz++) {
            if (chunks.getChunkNow(anchor.chunkX() + dx, anchor.chunkZ() + dz) == null) return false;
        }
        return true;
    }

    private void changeTicket(MinecraftServer server, Anchor anchor, boolean add) {
        var level = level(server, anchor);
        if (level == null) return;
        var position = new ChunkPos(anchor.chunkX(), anchor.chunkZ());
        if (add) level.getChunkSource().addTicketWithRadius(TICKET_TYPE, position, config.ticketRadius());
        else level.getChunkSource().removeTicketWithRadius(TICKET_TYPE, position, config.ticketRadius());
    }

    private static ServerLevel level(MinecraftServer server, Anchor anchor) {
        var id = Identifier.tryParse(anchor.dimension());
        return id == null ? null : server.getLevel(ResourceKey.create(Registries.DIMENSION, id));
    }
}
