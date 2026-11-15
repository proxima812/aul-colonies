package net.aulcolonies.core;

import net.aulcolonies.config.AulConfig;
import net.minecraft.server.MinecraftServer;

import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/** Серверные обработчики и команды обращаются сюда только из серверного потока. */
public final class ModBootstrap {
    private final AulConfig config;
    private final String version;
    private final String minecraftVersion;
    private final Map<MinecraftServer, ServerSession> sessions = new IdentityHashMap<>();

    public ModBootstrap(AulConfig config, String version, String minecraftVersion) {
        this.config = Objects.requireNonNull(config, "config");
        this.version = Objects.requireNonNull(version, "version");
        this.minecraftVersion = Objects.requireNonNull(minecraftVersion, "minecraftVersion");
    }

    public void start(MinecraftServer server) {
        Objects.requireNonNull(server, "server");
        if (sessions.containsKey(server)) {
            ModConstants.LOGGER.warn("[AUL Colonies] Server session already initialized");
            return;
        }
        sessions.put(server, new ServerSession(config));
        ModConstants.LOGGER.info("[AUL Colonies] Server session started; enabled={}; persistence not implemented",
                config.general().enabled());
    }

    public void stop(MinecraftServer server) {
        if (sessions.remove(server) != null) {
            ModConstants.LOGGER.info("[AUL Colonies] Server session released");
        }
    }

    public Optional<ServerSession> session(MinecraftServer server) {
        return Optional.ofNullable(sessions.get(server));
    }

    public String version() { return version; }
    public String minecraftVersion() { return minecraftVersion; }
}
