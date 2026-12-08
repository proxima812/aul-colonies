package net.aulcolonies.core;

import net.aulcolonies.config.AulConfig;
import net.aulcolonies.construction.ConstructionJournal;
import net.aulcolonies.economy.ReservationJournal;
import net.aulcolonies.economy.VillagePriorities;
import net.aulcolonies.village.VillageManager;
import net.aulcolonies.integration.fabric.CitizenController;
import net.aulcolonies.integration.fabric.VillageDiscovery;
import net.aulcolonies.integration.fabric.WarehouseMonitor;
import net.aulcolonies.warehouse.WarehouseJournal;

import java.util.Objects;

/** Состояние конкретного сервера; не хранит ссылок на клиент или другие миры. */
public record ServerSession(AulConfig config, VillageManager villages, boolean persistenceAvailable, String diagnostic,
                            VillageDiscovery discovery, WarehouseJournal warehouses, WarehouseMonitor warehouseMonitor,
                            CitizenController citizens, ReservationJournal reservations, VillagePriorities priorities) {
    public ServerSession(AulConfig config, VillageManager villages, boolean persistenceAvailable, String diagnostic) {
        this(config, villages, persistenceAvailable, diagnostic, new WarehouseJournal(() -> {}, villages.writable()));
    }
    public ServerSession(AulConfig config, VillageManager villages, boolean persistenceAvailable, String diagnostic, WarehouseJournal warehouses) {
        this(config, villages, persistenceAvailable, diagnostic, warehouses, new ReservationJournal());
    }
    public ServerSession(AulConfig config, VillageManager villages, boolean persistenceAvailable, String diagnostic, WarehouseJournal warehouses,
                         ReservationJournal reservations) {
        this(config, villages, persistenceAvailable, diagnostic, warehouses, reservations, new ConstructionJournal());
    }
    public ServerSession(AulConfig config, VillageManager villages, boolean persistenceAvailable, String diagnostic, WarehouseJournal warehouses,
                         ReservationJournal reservations, ConstructionJournal constructions) {
        this(config, villages, persistenceAvailable, diagnostic, warehouses, reservations, constructions, new VillagePriorities());
    }
    /**
     * {@code priorities} — приоритеты категорий по поселениям. Из {@code VillageSavedData} приходят сохраняемые (схема 6);
     * конструкторы без этого параметра создают приоритеты только в памяти сессии.
     */
    public ServerSession(AulConfig config, VillageManager villages, boolean persistenceAvailable, String diagnostic, WarehouseJournal warehouses,
                         ReservationJournal reservations, ConstructionJournal constructions, VillagePriorities priorities) {
        this(config, villages, persistenceAvailable, diagnostic, new VillageDiscovery(config, villages), warehouses, new WarehouseMonitor(config, villages, warehouses),
                new CitizenController(config, villages, warehouses, constructions), reservations, priorities);
    }
    public ServerSession {
        Objects.requireNonNull(config, "config");
        Objects.requireNonNull(villages, "villages");
        Objects.requireNonNull(diagnostic, "diagnostic");
        Objects.requireNonNull(discovery, "discovery");
        Objects.requireNonNull(warehouses, "warehouses");
        Objects.requireNonNull(warehouseMonitor, "warehouseMonitor");
        Objects.requireNonNull(citizens, "citizens");
        Objects.requireNonNull(reservations, "reservations");
        Objects.requireNonNull(priorities, "priorities");
    }

    /** Изолированная непостоянная сессия для тестов прикладных компонентов. */
    public ServerSession(AulConfig config) { this(config, new VillageManager(), false, "in-memory"); }
}
