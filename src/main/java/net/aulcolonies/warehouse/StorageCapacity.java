package net.aulcolonies.warehouse;

/** Свободное место под произвольный предмет. Неполная стопка занимает ячейку. */
public record StorageCapacity(int empty, int total) {
    public StorageCapacity {
        if (empty < 0 || empty > total) throw new IllegalArgumentException("Invalid storage capacity");
    }

    public boolean low() {
        return total > 0 && 5L * empty < total;
    }
}
