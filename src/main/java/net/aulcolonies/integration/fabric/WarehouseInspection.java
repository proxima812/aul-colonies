package net.aulcolonies.integration.fabric;

import net.aulcolonies.worldgen.GlassWarehousePiece;
import net.aulcolonies.worldgen.WarehouseGeometry;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.LanternBlock;
import net.minecraft.world.level.block.state.properties.ChestType;

/** Вызывается только после проверки доступности всех чанков рамки; ничего не меняет и не читает предметы. */
final class WarehouseInspection {
    private WarehouseInspection() {}
    /**
     * Журнал не хранит стиль склада: старые миры содержат стеклянные склады, новые — каркасные (B2).
     * Слот исправен, если совпадает любой стиль; иначе причина берётся по стилю, который узнаётся по угловому столбу.
     */
    static String check(ServerLevel level, BlockPos origin, int turns, int slot, GlassWarehousePiece.Palette palette) {
        var current = new GlassWarehousePiece(origin, turns, slot, palette, GlassWarehousePiece.Style.CURRENT);
        var detail = check(level, current);
        if (detail.equals("OK")) return detail;
        var legacy = new GlassWarehousePiece(origin, turns, slot, palette, GlassWarehousePiece.Style.GLASS);
        var legacyDetail = check(level, legacy);
        if (legacyDetail.equals("OK") || level.getBlockState(legacy.worldPosition(0, 1, 0)).is(Blocks.GLASS)) return legacyDetail;
        return detail;
    }
    static String check(ServerLevel level, GlassWarehousePiece piece) {
        for (int x = 0; x < 7; x++) for (int z = 0; z < 7; z++) {
            for (int y = 0; y <= piece.top(); y++) {
                var expected = piece.expectedState(x, y, z);
                if (expected.isAir() || expected.is(Blocks.CHEST) || expected.is(Blocks.LANTERN)) continue;
                if (!level.getBlockState(piece.worldPosition(x, y, z)).is(expected.getBlock())) return y == 0 ? "FLOOR" : y >= 4 ? "ROOF" : "WALL_OR_DOOR";
            }
            if (x == 3 && z == 0) for (int y = 1; y <= 2; y++) {
                if (!level.getBlockState(piece.worldPosition(x, y, z)).isAir()) return "WALL_OR_DOOR";
            }
            if (x >= 2 && x <= 4 && z >= 1 && z <= 5) for (int y = 1; y <= 2; y++) {
                if (!level.getBlockState(piece.worldPosition(x, y, z)).isAir()) return "AISLE";
            }
            if (!supported(level, piece, x, z)) return "SUPPORT";
        }
        for (int x = 2; x <= 4; x++) {
            if (!level.getBlockState(piece.worldPosition(x, 0, -1)).is(piece.palette().floor().getBlock())) return "PORCH";
            for (int y = 1; y <= 3; y++) {
                var pos = piece.worldPosition(x, y, -1);
                var state = level.getBlockState(pos);
                if (!state.getFluidState().isEmpty() || !state.getCollisionShape(level, pos).isEmpty()) return "PORCH_BLOCKED";
            }
            if (!supported(level, piece, x, -1)) return "SUPPORT";
        }
        var light = level.getBlockState(piece.worldPosition(3, 3, 3));
        if (!light.is(Blocks.LANTERN) || !light.getValue(LanternBlock.HANGING)) return "LIGHT";
        for (var socket : WarehouseGeometry.chests(0)) {
            var position = piece.worldPosition(socket.cell().x(), 1, socket.cell().z());
            var state = level.getBlockState(position);
            if (!state.is(Blocks.CHEST)) return "CHEST_MISSING";
            if (!state.getFluidState().isEmpty()) return "CHEST_WATER";
            var expected = Direction.valueOf(socket.facing().rotate(piece.turns()).name());
            if (state.getValue(ChestBlock.FACING) != expected
                    || state.getValue(ChestBlock.TYPE) != (socket.left() ? ChestType.LEFT : ChestType.RIGHT)) return "CHEST_PAIR";
            if (!level.getBlockState(position.above()).isAir() || !level.getBlockState(position.relative(expected)).isAir()) return "CHEST_ACCESS";
            var container = ChestBlock.getContainer((ChestBlock) Blocks.CHEST, state, level, position, false);
            if (container == null || container.getContainerSize() != 54) return "CHEST_BLOCKED";
        }
        return "OK";
    }
    private static boolean supported(ServerLevel level, GlassWarehousePiece piece, int x, int z) {
        for (int depth = 1; depth <= 8; depth++) {
            var pos = piece.worldPosition(x, -depth, z);
            if (pos.getY() < level.getMinY()) return false;
            var state = level.getBlockState(pos);
            if (!state.getFluidState().isEmpty()) return false;
            if (!state.isAir() && !state.canBeReplaced()) return true;
        }
        return false;
    }
}
