package net.aulcolonies.core;

import net.aulcolonies.config.AulConfig;
import net.aulcolonies.village.VillageManager;

import java.util.Objects;

/** Состояние конкретного сервера; не хранит ссылок на клиент или другие миры. */
public record ServerSession(AulConfig config, VillageManager villages) {
    public ServerSession {
        Objects.requireNonNull(config, "config");
        Objects.requireNonNull(villages, "villages");
    }

    public ServerSession(AulConfig config) { this(config, new VillageManager()); }
}
