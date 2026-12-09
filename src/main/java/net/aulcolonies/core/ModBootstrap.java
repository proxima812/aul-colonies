package net.aulcolonies.core;

import net.aulcolonies.config.AulConfig;
import net.aulcolonies.persistence.VillageSavedData;
import net.aulcolonies.integration.fabric.SettlementContainers;
import net.aulcolonies.integration.fabric.VillageDiscovery;
import net.aulcolonies.integration.fabric.VillageDevelopment;
import net.aulcolonies.integration.fabric.VillageEconomy;
import net.aulcolonies.village.DiscoveryQueue;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.server.MinecraftServer;

import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;

/** Серверные обработчики и команды обращаются сюда только из серверного потока. */
public final class ModBootstrap {
    private final AulConfig config;
    private final String version;
    private final String minecraftVersion;
    private final Map<MinecraftServer, ServerSession> sessions = new IdentityHashMap<>();
    private final Function<MinecraftServer, ServerSession> sessionFactory;
    private final Map<MinecraftServer, DiscoveryQueue<VillageDiscovery.ChunkRef>> pendingChunks = new IdentityHashMap<>();
    /** Адаптер экономики сессии; резервы задач хранятся в журнале сессии (SavedData), а не здесь. */
    private final Map<MinecraftServer, VillageEconomy> economies = new IdentityHashMap<>();
    /** План развития сессии: последние решения в памяти, стройки — в журнале строек. */
    private final Map<MinecraftServer, VillageDevelopment> developments = new IdentityHashMap<>();
    /** Время подсистем по тикам для {@code /aul debug perf}. */
    private final Map<MinecraftServer, PerfMetrics> metrics = new IdentityHashMap<>();

    public ModBootstrap(AulConfig config, String version, String minecraftVersion) {
        this(config, version, minecraftVersion, server -> {
            var loaded = VillageSavedData.open(server);
            return new ServerSession(config, loaded.villages(), loaded.available(), loaded.diagnostic(), loaded.warehouses(), loaded.reservations(),
                    loaded.constructions(), loaded.priorities());
        });
    }

    public ModBootstrap(AulConfig config, String version, String minecraftVersion,
                        Function<MinecraftServer, ServerSession> sessionFactory) {
        this.config = Objects.requireNonNull(config, "config");
        this.version = Objects.requireNonNull(version, "version");
        this.minecraftVersion = Objects.requireNonNull(minecraftVersion, "minecraftVersion");
        this.sessionFactory = Objects.requireNonNull(sessionFactory, "sessionFactory");
    }

    public void start(MinecraftServer server) {
        Objects.requireNonNull(server, "server");
        if (sessions.containsKey(server)) {
            ModConstants.LOGGER.warn("[AUL Colonies] Server session already initialized");
            return;
        }
        var session = sessionFactory.apply(server);
        sessions.put(server, session);
        var economy = new VillageEconomy(session.reservations());
        // План запросов изготавливает по настоящим рецептам верстака сервера; индекс строится при первом обращении.
        // Печь (A27): рецепты плавки сервера партиями с топливом, заказы по ним получает плавильщик.
        economy.setRecipes(net.aulcolonies.economy.RecipeBook.union(new net.aulcolonies.integration.fabric.VanillaRecipeBook(server),
                new net.aulcolonies.integration.fabric.SmeltingRecipeBook(server)));
        economies.put(server, economy);
        developments.put(server, new VillageDevelopment());
        metrics.put(server, new PerfMetrics());
        var pending = pendingChunks.remove(server);
        if (pending != null) pending.snapshot().forEach(ref -> {
            session.discovery().loaded(ref); session.warehouseMonitor().loaded(ref);
        });
        if (pending != null && pending.rejected() > 0) {
            ModConstants.LOGGER.warn("[AUL Colonies] Startup discovery queue overflow: {}; skipped chunks require reload", pending.rejected());
        }
        session.discovery().restoreAvailability(server);
        ModConstants.LOGGER.info("[AUL Colonies] Server session started; enabled={}; persistence={}; villages={}",
                config.general().enabled(), session.persistenceAvailable() ? "ready" : "protected", session.villages().villages().size());
    }

    public void stop(MinecraftServer server) {
        pendingChunks.remove(server);
        economies.remove(server);
        developments.remove(server);
        metrics.remove(server);
        if (sessions.remove(server) != null) {
            ModConstants.LOGGER.info("[AUL Colonies] Server session released");
        }
    }

    public Optional<ServerSession> session(MinecraftServer server) {
        return Optional.ofNullable(sessions.get(server));
    }

    public void chunkLoaded(ServerLevel level, LevelChunk chunk) {
        var reference = VillageDiscovery.ChunkRef.of(level, chunk);
        var session = sessions.get(level.getServer());
        if (session != null) { session.discovery().loaded(reference); session.warehouseMonitor().loaded(reference); }
        else pendingChunks.computeIfAbsent(level.getServer(), ignored -> new DiscoveryQueue<>(VillageDiscovery.CHUNK_CAPACITY)).add(reference);
    }

    public void chunkUnloaded(ServerLevel level, LevelChunk chunk) {
        var reference = VillageDiscovery.ChunkRef.of(level, chunk);
        var session = sessions.get(level.getServer());
        if (session != null) { session.discovery().unloaded(reference); session.warehouseMonitor().unloaded(reference); }
        else {
            var pending = pendingChunks.get(level.getServer());
            if (pending != null) pending.remove(reference);
        }
    }

    /** Игрок разрушил сундук; зарегистрированный контейнер снимается с учёта. */
    public void chestBroken(ServerLevel level, BlockPos pos) {
        var session = sessions.get(level.getServer());
        if (session != null) SettlementContainers.blockBroken(level, session.warehouses(), pos);
    }

    public void tick(MinecraftServer server) {
        var session = sessions.get(server);
        var economy = economies.get(server);
        var perf = metrics.computeIfAbsent(server, ignored -> new PerfMetrics());
        // Сохранённые стройки восстанавливаются до первого тика жителей: строитель сразу находит свою стройку.
        if (session != null && economy != null) session.citizens().constructions().restore(server, session.villages(), economy);
        if (session != null) {
            perf.measure("discovery", () -> session.discovery().tick(server));
            perf.measure("warehouses", () -> session.warehouseMonitor().tick(server));
            perf.measure("citizens", () -> session.citizens().tick(server));
        }
        if (session != null && economy != null) perf.measure("economy", () -> economy.tick(server, session.villages(), session.warehouses()));
        // Мэр решает до пересчёта плана: его поправки приоритетов входят в этот же пересчёт.
        if (session != null && economy != null) perf.measure("governance", () -> economy.governance().tick(server, session, economy));
        if (session != null && economy != null) perf.measure("requests", () -> economy.requests().tick(server, session, economy));
        var development = developments.get(server);
        if (session != null && economy != null && development != null) perf.measure("development", () -> development.tick(server, session, economy));
        perf.endTick();
    }

    public Optional<PerfMetrics> metrics(MinecraftServer server) {
        return Optional.ofNullable(metrics.get(server));
    }

    public Optional<VillageDevelopment> development(MinecraftServer server) {
        return Optional.ofNullable(developments.get(server));
    }

    public Optional<VillageEconomy> economy(MinecraftServer server) {
        return Optional.ofNullable(economies.get(server));
    }

    public String version() { return version; }
    public AulConfig config() { return config; }
    public String minecraftVersion() { return minecraftVersion; }
}
