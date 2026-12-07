package net.aulcolonies.integration.fabric;

import net.aulcolonies.village.Village;
import net.aulcolonies.village.VillageLocation;
import net.aulcolonies.warehouse.ContainerRegistry;
import net.aulcolonies.warehouse.SettlementContainer;
import net.aulcolonies.warehouse.WarehouseJournal;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.state.properties.ChestType;

import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Регистрация дополнительных сундуков поселения командой и обработка их разрушения игроком.
 * Остальные способы разрушения (взрыв, /setblock) обнаруживаются лениво: такой контейнер
 * становится UNAVAILABLE для учёта и доставки, пока его не снимут или не зарегистрируют заново.
 */
public final class SettlementContainers {
    private SettlementContainers() {}

    public enum Outcome {
        ADDED, REPLACED, UNCHANGED, FOREIGN_OWNER, LIMIT, PROTECTED, WRONG_DIMENSION, UNLOADED,
        NOT_CHEST, LOOT_TABLE, OUTSIDE_TERRITORY, GENERATED_WAREHOUSE;

        public boolean success() { return this == ADDED || this == REPLACED || this == UNCHANGED; }
    }

    /** @param owner владелец, если блок уже закреплён за другим поселением */
    public record Registration(Outcome outcome, Optional<SettlementContainer> container, Optional<UUID> owner) {
        static Registration of(Outcome outcome) { return new Registration(outcome, Optional.empty(), Optional.empty()); }
    }

    public enum Status { AVAILABLE, UNLOADED, UNAVAILABLE }

    public record Entry(SettlementContainer container, Status status) {}

    public static Registration register(ServerLevel level, Village village, WarehouseJournal journal, BlockPos pos) {
        if (!journal.writable()) return Registration.of(Outcome.PROTECTED);
        var dimension = level.dimension().identifier().toString();
        if (!dimension.equals(village.center().dimension())) return Registration.of(Outcome.WRONG_DIMENSION);
        var chunk = level.getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4);
        if (chunk == null) return Registration.of(Outcome.UNLOADED);
        var state = chunk.getBlockState(pos);
        if (!state.is(Blocks.CHEST)) return Registration.of(Outcome.NOT_CHEST);
        if (!WarehouseContainers.usableChest(chunk, pos)) return Registration.of(Outcome.LOOT_TABLE);
        var blocks = new java.util.ArrayList<BlockPos>(List.of(pos.immutable()));
        if (state.getValue(ChestBlock.TYPE) != ChestType.SINGLE) {
            var partner = pos.relative(ChestBlock.getConnectedDirection(state));
            var partnerChunk = level.getChunkSource().getChunkNow(partner.getX() >> 4, partner.getZ() >> 4);
            if (partnerChunk == null) return Registration.of(Outcome.UNLOADED);
            var partnerState = partnerChunk.getBlockState(partner);
            if (!partnerState.is(Blocks.CHEST) || partnerState.getValue(ChestBlock.TYPE) == ChestType.SINGLE
                    || !partner.relative(ChestBlock.getConnectedDirection(partnerState)).equals(pos)) return Registration.of(Outcome.NOT_CHEST);
            if (!WarehouseContainers.usableChest(partnerChunk, partner)) return Registration.of(Outcome.LOOT_TABLE);
            blocks.add(partner.immutable());
        }
        // Порядок половин не зависит от того, по какой из них вызвали команду.
        blocks.sort(Comparator.<BlockPos>comparingInt(BlockPos::getX).thenComparingInt(BlockPos::getZ));
        for (var block : blocks) {
            if (!inside(village, block)) return Registration.of(Outcome.OUTSIDE_TERRITORY);
            if (WarehouseContainers.insideGeneratedWarehouse(journal, dimension, block)) return Registration.of(Outcome.GENERATED_WAREHOUSE);
        }
        var container = new SettlementContainer(village.id().value(), blocks.stream().map(block -> location(dimension, block)).toList());
        var registry = journal.containers();
        var change = registry.register(container);
        if (change == ContainerRegistry.Change.FOREIGN_OWNER) {
            var owner = container.blocks().stream().map(registry::at).flatMap(Optional::stream)
                    .map(SettlementContainer::villageId).filter(id -> !id.equals(village.id().value())).findFirst();
            return new Registration(Outcome.FOREIGN_OWNER, Optional.empty(), owner);
        }
        var outcome = switch (change) {
            case ADDED -> Outcome.ADDED;
            case REPLACED -> Outcome.REPLACED;
            case UNCHANGED -> Outcome.UNCHANGED;
            default -> Outcome.LIMIT;
        };
        return new Registration(outcome, outcome.success() ? Optional.of(container) : Optional.empty(), Optional.empty());
    }

    /** Снимает контейнер целиком (обе половины двойного сундука). */
    public static Optional<SettlementContainer> unregister(ServerLevel level, WarehouseJournal journal, BlockPos pos) {
        if (!journal.writable()) throw new IllegalStateException("Warehouse journal is protected");
        return journal.containers().remove(location(level.dimension().identifier().toString(), pos));
    }

    /** Игрок разрушил блок: снимаем его с учёта, уцелевшая половина двойного сундука остаётся одиночной. */
    public static boolean blockBroken(ServerLevel level, WarehouseJournal journal, BlockPos pos) {
        if (!journal.writable()) return false;
        return journal.containers().detach(location(level.dimension().identifier().toString(), pos));
    }

    /** Текущее состояние контейнеров поселения; без загрузки чанков и без изменений. */
    public static List<Entry> list(ServerLevel level, Village village, WarehouseJournal journal) {
        if (!journal.writable()) throw new IllegalStateException("Warehouse journal is protected");
        var storage = WarehouseContainers.forVillage(village, journal);
        return journal.containers().forVillage(village.id().value()).stream().map(container -> {
            var first = container.blocks().getFirst();
            var pos = new BlockPos(first.x(), first.y(), first.z());
            var status = storage.pairs().stream().filter(pair -> pair.registered() && pair.left().equals(pos)).findFirst()
                    .map(pair -> switch (storage.open(level, pair).status()) {
                        case AVAILABLE -> Status.AVAILABLE;
                        case UNLOADED -> Status.UNLOADED;
                        case UNAVAILABLE -> Status.UNAVAILABLE;
                    }).orElse(Status.UNAVAILABLE);
            return new Entry(container, status);
        }).toList();
    }

    static boolean inside(Village village, BlockPos pos) {
        long dx = (long) pos.getX() - village.center().x();
        long dz = (long) pos.getZ() - village.center().z();
        long radius = village.radius();
        return Math.abs(dx) <= radius && Math.abs(dz) <= radius && dx * dx + dz * dz <= radius * radius;
    }

    private static VillageLocation location(String dimension, BlockPos pos) {
        return new VillageLocation(dimension, pos.getX(), pos.getY(), pos.getZ());
    }
}
