package net.aulcolonies.integration.fabric;

import net.aulcolonies.config.AulConfig;
import net.aulcolonies.config.AulConfig.Simulation.Activation;
import net.aulcolonies.core.ModBootstrap;
import net.aulcolonies.core.ModConstants;
import net.aulcolonies.village.SimulationAnchorPlanner;
import net.aulcolonies.village.SimulationAnchorPlanner.Anchor;
import net.aulcolonies.village.Village;
import net.aulcolonies.village.VillageId;
import net.aulcolonies.village.VillageManager;
import net.aulcolonies.village.VillageState;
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
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.chunk.storage.SerializableChunkData;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

/**
 * Удерживает области поселений (кроме ABANDONED) собственными непостоянными тикетами (не сохраняются в мир) по явной
 * политике {@code simulation.activation}. Тикет ставится только на область, которая уже загружена или подтверждена
 * на диске полностью сгенерированной, поэтому не порождает генерацию новых чанков. При нехватке бюджета области
 * сменяются по очереди ({@code rotationIntervalTicks}). Чужие тикеты и принудительно загруженные чанки не трогаются:
 * ставится и снимается только тип {@link #TICKET_TYPE}. Пауза пустого выделенного сервера отменяется только при
 * {@code preventEmptyServerPause}; {@code server.properties} не меняется.
 */
public final class VillageSimulationAnchors {
    public static final int UPDATE_INTERVAL_TICKS = 100;
    /** Повторная проверка области, которой нет на диске целиком (например, после ручной прогрузки). */
    static final int PROBE_RETRY_TICKS = 12000;
    /** Сколько областей одновременно читается с диска; одна новая проверка за обновление. */
    static final int MAX_PENDING_PROBES = 2;
    /** Загрузка + симуляция + удержание измерения активным; без FLAG_PERSIST и без таймаута. */
    public static final TicketType TICKET_TYPE = Registry.register(BuiltInRegistries.TICKET_TYPE,
            Identifier.fromNamespaceAndPath(ModConstants.MOD_ID, "village_simulation"),
            new TicketType(TicketType.NO_TIMEOUT,
                    TicketType.FLAG_LOADING | TicketType.FLAG_SIMULATION | TicketType.FLAG_KEEP_DIMENSION_ACTIVE));

    /** Контроллеры запущенных серверов; доступ только из серверного потока (жизненный цикл, тик, mixin паузы). */
    private static final Map<MinecraftServer, VillageSimulationAnchors> CONTROLLERS = new IdentityHashMap<>();

    private final AulConfig.Simulation config;
    private final boolean enabled;
    private Map<VillageId, Anchor> held = Map.of();
    private final Map<VillageId, Long> served = new HashMap<>();
    private final Set<Anchor> verified = new HashSet<>();
    private final Map<Anchor, Long> rejectedUntil = new HashMap<>();
    private final Map<Anchor, CompletableFuture<Boolean>> probes = new LinkedHashMap<>();
    private int ticks;
    private long lastUpdateTick = -1;
    private long sinceRotation;
    private boolean active;
    private boolean keepServerAwake;

    public VillageSimulationAnchors(AulConfig config) {
        this.config = Objects.requireNonNull(config, "config").simulation();
        this.enabled = config.general().enabled() && this.config.activation() != Activation.OFF;
        this.keepServerAwake = enabled && this.config.preventEmptyServerPause();
    }

    /** Подключает контроллер к жизненному циклу; вызывается в onInitialize до заморозки реестров. */
    public static void register(ModBootstrap bootstrap) {
        ServerLifecycleEvents.SERVER_STARTED.register(server -> {
            var controller = new VillageSimulationAnchors(bootstrap.config());
            CONTROLLERS.put(server, controller);
            controller.logStartup(server);
        });
        ServerLifecycleEvents.SERVER_STOPPING.register(server -> {
            var controller = CONTROLLERS.remove(server);
            if (controller != null) controller.releaseAll(server);
        });
        ServerTickEvents.END_SERVER_TICK.register(server -> {
            var controller = CONTROLLERS.get(server);
            if (controller != null) bootstrap.session(server).ifPresent(session -> controller.tick(server, session.villages()));
        });
    }

    /**
     * Отменяет паузу пустого выделенного сервера, пока это разрешено политикой и есть что симулировать.
     * Вызывается из {@code MinecraftServer.tickServer} в серверном потоке. Пока сервер на паузе, тик мода
     * не идёт, поэтому решение принимается заранее и не зависит от числа игроков.
     */
    public static boolean suppressesEmptyPause(MinecraftServer server) {
        var controller = CONTROLLERS.get(server);
        return controller != null && controller.keepServerAwake;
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
        long now = server.getTickCount();
        long elapsed = lastUpdateTick < 0 ? 0 : Math.max(0, now - lastUpdateTick);
        lastUpdateTick = now;
        for (var id : held.keySet()) served.merge(id, elapsed, Long::sum);

        boolean nowActive = enabled && (config.activation() == Activation.ALWAYS
                || (config.activation() == Activation.NO_PLAYERS && server.getPlayerCount() == 0));
        if (nowActive != active) {
            ModConstants.LOGGER.info("[AUL Colonies] Village simulation anchors {} (activation={}, players={})",
                    nowActive ? "active" : "inactive", config.activation().id(), server.getPlayerCount());
            active = nowActive;
        }
        boolean rotate = false;
        if (active && config.rotationIntervalTicks() > 0) {
            sinceRotation += elapsed;
            if (sinceRotation >= config.rotationIntervalTicks()) { rotate = true; sinceRotation = 0; }
        }

        markLoadedActive(server, villages);
        var all = villages.villages();
        var candidates = all.stream().filter(village -> village.state() != VillageState.ABANDONED).toList();
        forgetMissing(candidates);
        if (active) probeSavedAreas(server, candidates, now); else probes.clear();

        var budget = active ? new SimulationAnchorPlanner.Budget(config.maxLoadedVillages(), config.maxLoadedChunks(), config.chunksPerAnchor())
                : new SimulationAnchorPlanner.Budget(0, 0, config.chunksPerAnchor());
        var plan = SimulationAnchorPlanner.plan(all, held, budget,
                anchor -> verified.contains(anchor) || areaLoaded(server, anchor),
                id -> served.getOrDefault(id, 0L), rotate);
        for (var anchor : plan.removed()) changeTicket(server, anchor, false);
        for (var anchor : plan.added()) changeTicket(server, anchor, true);
        held = new LinkedHashMap<>(plan.held());
        // Пока политика активна, будить сервер стоит только при удерживаемых или проверяемых областях;
        // иначе (игроки в сети при no_players) — при любом поселении, которое может понадобиться после их выхода.
        keepServerAwake = enabled && config.preventEmptyServerPause()
                && (active ? !held.isEmpty() || !probes.isEmpty() : !candidates.isEmpty());
        if (!plan.added().isEmpty() || !plan.removed().isEmpty()) {
            ModConstants.LOGGER.info("[AUL Colonies] Village simulation anchors: villages={}, areas={}, added={}, removed={}, rotation={}",
                    held.size(), plan.anchors().size(), plan.added().size(), plan.removed().size(), rotate);
        }
        return plan;
    }

    /** Снимает все тикеты контроллера (остановка сервера или отключение). Только свой тип тикета. */
    public void releaseAll(MinecraftServer server) {
        for (var anchor : Set.copyOf(held.values())) changeTicket(server, anchor, false);
        held = Map.of();
        probes.clear();
        keepServerAwake = false;
    }

    private void logStartup(MinecraftServer server) {
        if (!enabled) return;
        ModConstants.LOGGER.info("[AUL Colonies] Village simulation policy: activation={}, maxLoadedVillages={}, maxLoadedChunks={}, "
                        + "chunksPerArea={}, rotationIntervalTicks={}, preventEmptyServerPause={}",
                config.activation().id(), config.maxLoadedVillages(), config.maxLoadedChunks(), config.chunksPerAnchor(),
                config.rotationIntervalTicks(), config.preventEmptyServerPause());
        int chunks = config.chunksPerAnchor();
        if (chunks > config.maxLoadedChunks()) {
            ModConstants.LOGGER.warn("[AUL Colonies] simulation.maxLoadedChunks={} is below one village area ({} chunks); no village will be kept loaded",
                    config.maxLoadedChunks(), chunks);
        }
        if (server instanceof DedicatedServer dedicated && dedicated.pauseWhenEmptySeconds() > 0) {
            if (config.preventEmptyServerPause()) {
                ModConstants.LOGGER.info("[AUL Colonies] pause-when-empty-seconds={} is suppressed while village areas are kept or checked "
                        + "(simulation.preventEmptyServerPause); server.properties is unchanged.", dedicated.pauseWhenEmptySeconds());
            } else {
                ModConstants.LOGGER.warn("[AUL Colonies] pause-when-empty-seconds={} pauses the whole server without players; "
                        + "kept village areas do not tick while paused. Set simulation.preventEmptyServerPause=true "
                        + "or pause-when-empty-seconds=0 to simulate without players.", dedicated.pauseWhenEmptySeconds());
            }
        }
    }

    /**
     * Удерживаемое поселение, чей центр уже загружен нашим тикетом, снова ACTIVE — то же правило, что у
     * {@code VillageDiscovery.restoreAvailability}: ACTIVE означает «центральный чанк загружен». Без этого
     * поселение, возвращённое с диска после рестарта или ротации, ждало бы повторного обнаружения.
     */
    private void markLoadedActive(MinecraftServer server, VillageManager villages) {
        if (!villages.writable()) return;
        for (var entry : held.entrySet()) {
            var village = villages.find(entry.getKey()).orElse(null);
            if (village == null || village.state() != VillageState.DORMANT) continue;
            var level = level(server, entry.getValue());
            if (level != null && level.getChunkSource().getChunkNow(entry.getValue().chunkX(), entry.getValue().chunkZ()) != null
                    && entry.getValue().equals(Anchor.of(village))) {
                villages.changeState(village.id(), VillageState.ACTIVE);
            }
        }
    }

    /** Убирает учёт исчезнувших и неактивных поселений; кэш проверок — только для их нынешних якорей. */
    private void forgetMissing(List<Village> candidates) {
        var ids = new HashSet<VillageId>();
        var anchors = new HashSet<Anchor>();
        for (var village : candidates) { ids.add(village.id()); anchors.add(Anchor.of(village)); }
        served.keySet().retainAll(ids);
        verified.retainAll(anchors);
        rejectedUntil.keySet().retainAll(anchors);
        probes.keySet().retainAll(anchors);
    }

    /**
     * Читает с диска статусы чанков областей, которые сейчас не загружены (например, после рестарта без игроков).
     * Чтение идёт через очередь ввода-вывода чанков и ничего не генерирует; область годится, только если все её
     * FULL-чанки уже сохранены со статусом {@code minecraft:full}.
     */
    private void probeSavedAreas(MinecraftServer server, List<Village> candidates, long now) {
        for (var iterator = probes.entrySet().iterator(); iterator.hasNext(); ) {
            var entry = iterator.next();
            if (!entry.getValue().isDone()) continue;
            if (entry.getValue().getNow(false)) verified.add(entry.getKey());
            else rejectedUntil.put(entry.getKey(), now + PROBE_RETRY_TICKS);
            iterator.remove();
        }
        if (probes.size() >= MAX_PENDING_PROBES) return;
        var heldAnchors = Set.copyOf(held.values());
        var order = candidates.stream()
                .sorted(Comparator.<Village>comparingLong(village -> served.getOrDefault(village.id(), 0L))
                        .thenComparingLong(Village::createdAtGameTick).thenComparing(village -> village.id().value()))
                .toList();
        for (var village : order) {
            var anchor = Anchor.of(village);
            if (heldAnchors.contains(anchor) || verified.contains(anchor) || probes.containsKey(anchor)
                    || rejectedUntil.getOrDefault(anchor, Long.MIN_VALUE) > now || areaLoaded(server, anchor)) continue;
            probes.put(anchor, probe(server, anchor));
            return;
        }
    }

    private CompletableFuture<Boolean> probe(MinecraftServer server, Anchor anchor) {
        var level = level(server, anchor);
        if (level == null) return CompletableFuture.completedFuture(false);
        int radius = config.ticketRadius();
        var chunks = level.getChunkSource();
        var parts = new ArrayList<CompletableFuture<Boolean>>();
        for (int dx = -radius; dx <= radius; dx++) for (int dz = -radius; dz <= radius; dz++) {
            int x = anchor.chunkX() + dx, z = anchor.chunkZ() + dz;
            if (chunks.getChunkNow(x, z) != null) continue;
            parts.add(chunks.chunkMap.read(new ChunkPos(x, z)).thenApply(tag -> tag
                    .map(data -> SerializableChunkData.getChunkStatusFromTag(data).isOrAfter(ChunkStatus.FULL))
                    .orElse(false)));
        }
        return CompletableFuture.allOf(parts.toArray(CompletableFuture[]::new))
                .thenApply(ignored -> parts.stream().allMatch(CompletableFuture::join))
                .exceptionally(error -> false);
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
