package net.aulcolonies.warehouse;

import net.aulcolonies.village.VillageLocation;

import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * Контейнер, вручную закреплённый за поселением: одиночный сундук (один блок)
 * или двойной (две соседние половины на одной высоте). Состояние блоков мира здесь не хранится.
 */
public record SettlementContainer(UUID villageId, List<VillageLocation> blocks) {
    public SettlementContainer {
        Objects.requireNonNull(villageId, "villageId");
        blocks = List.copyOf(blocks);
        if (blocks.isEmpty() || blocks.size() > 2) throw new IllegalArgumentException("Container must have one or two blocks");
        for (var block : blocks) {
            if (!block.dimension().matches("[a-z0-9_.-]+:[a-z0-9/._-]+")
                    || Math.abs((long) block.x()) > 30_000_000 || Math.abs((long) block.z()) > 30_000_000
                    || block.y() < -2032 || block.y() > 2031) throw new IllegalArgumentException("Container outside world bounds");
        }
        if (blocks.size() == 2) {
            var first = blocks.get(0);
            var second = blocks.get(1);
            long dx = Math.abs((long) first.x() - second.x());
            long dz = Math.abs((long) first.z() - second.z());
            if (!first.dimension().equals(second.dimension()) || first.y() != second.y() || dx + dz != 1) {
                throw new IllegalArgumentException("Double container halves must be horizontal neighbours");
            }
        }
    }

    public String dimension() { return blocks.getFirst().dimension(); }

    public boolean includes(VillageLocation location) { return blocks.contains(location); }
}
