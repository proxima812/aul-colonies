package net.aulcolonies.integration.fabric;

import net.aulcolonies.village.Village;
import net.aulcolonies.warehouse.StorageCapacity;
import net.aulcolonies.warehouse.WarehouseJournal;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.Container;

import java.util.HashMap;
import java.util.Map;

/** Текущие остатки зарегистрированных пар. Чтение без сохранения и принудительной загрузки. */
public final class WarehouseStock {
    private WarehouseStock() {}

    public record Snapshot(int available, int unloaded, int unavailable, StorageCapacity capacity, Map<Identifier, Long> items) {
        public Snapshot { items = Map.copyOf(items); }
    }

    public static Snapshot read(ServerLevel level, Village village, WarehouseJournal journal) {
        if (!journal.writable()) throw new IllegalStateException("Warehouse journal is protected");
        var dimension = level.dimension().identifier().toString();
        if (!dimension.equals(village.center().dimension())) throw new IllegalArgumentException("Wrong village dimension");
        var storage = WarehouseContainers.forVillage(village, journal);
        var items = new HashMap<Identifier, Long>();
        int available = 0;
        int unloaded = 0;
        int unavailable = 0;
        int empty = 0;
        int total = 0;
        for (var pair : storage.pairs()) {
            var access = storage.open(level, pair);
            switch (access.status()) {
                case UNLOADED -> unloaded++;
                case UNAVAILABLE -> unavailable++;
                case AVAILABLE -> {
                    total += access.container().getContainerSize();
                    empty += count(access.container(), items);
                    available++;
                }
            }
        }
        return new Snapshot(available, unloaded, unavailable, new StorageCapacity(empty, total), items);
    }

    /** Добавляет остатки и возвращает число пустых ячеек за тот же обход. */
    private static int count(Container chest, Map<Identifier, Long> items) {
        int empty = 0;
        for (int slot = 0; slot < chest.getContainerSize(); slot++) {
            var stack = chest.getItem(slot);
            if (stack.isEmpty()) empty++;
            else items.merge(BuiltInRegistries.ITEM.getKey(stack.getItem()), (long) stack.getCount(), Long::sum);
        }
        return empty;
    }
}
