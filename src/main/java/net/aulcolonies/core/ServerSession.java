package net.aulcolonies.core;

import net.aulcolonies.config.AulConfig;
import net.aulcolonies.village.VillageManager;
import net.aulcolonies.integration.fabric.VillageDiscovery;

import java.util.Objects;

/** Состояние конкретного сервера; не хранит ссылок на клиент или другие миры. */
public record ServerSession(AulConfig config, VillageManager villages, boolean persistenceAvailable, String diagnostic,
                            VillageDiscovery discovery) {
    public ServerSession(AulConfig config, VillageManager villages, boolean persistenceAvailable, String diagnostic) {
        this(config, villages, persistenceAvailable, diagnostic, new VillageDiscovery(config, villages));
    }
    public ServerSession {
        Objects.requireNonNull(config, "config");
        Objects.requireNonNull(villages, "villages");
        Objects.requireNonNull(diagnostic, "diagnostic");
        Objects.requireNonNull(discovery, "discovery");
    }

    /** Изолированная непостоянная сессия для тестов прикладных компонентов. */
    public ServerSession(AulConfig config) { this(config, new VillageManager(), false, "in-memory"); }
}
