package net.aulcolonies.worldgen;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.LanternBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.ChestType;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.levelgen.structure.StructurePiece;
import net.minecraft.world.level.levelgen.structure.pieces.StructurePieceSerializationContext;

/** Один авторский склад; генератор трёх площадок подключается отдельным шагом. */
public final class GlassWarehousePiece extends StructurePiece {
    public static final int FORMAT_VERSION = 1;
    private BlockPos origin;
    private final int turns;
    private final int slot;
    private final Palette palette;

    public GlassWarehousePiece(BlockPos origin, int turns, int slot, Palette palette) {
        super(WarehousePieces.GLASS_WAREHOUSE, 0, bounds(origin, Math.floorMod(turns, 4)));
        this.origin = origin.immutable();
        this.turns = Math.floorMod(turns, 4);
        if (slot < 0 || slot > 2) throw new IllegalArgumentException("Warehouse slot must be 0..2");
        this.slot = slot;
        this.palette = java.util.Objects.requireNonNull(palette);
        setOrientation(null);
    }

    public GlassWarehousePiece(CompoundTag tag) {
        super(WarehousePieces.GLASS_WAREHOUSE, tag);
        if (tag.getIntOr("aulVersion", -1) != FORMAT_VERSION) throw new IllegalArgumentException("Unsupported warehouse piece format");
        origin = new BlockPos(tag.getInt("floorX").orElseThrow(), tag.getInt("floorY").orElseThrow(), tag.getInt("floorZ").orElseThrow());
        turns = tag.getInt("turns").orElseThrow();
        slot = tag.getInt("slot").orElseThrow();
        palette = Palette.valueOf(tag.getString("palette").orElseThrow());
        if (turns < 0 || turns > 3 || slot < 0 || slot > 2 || !boundingBox.equals(bounds(origin, turns))) {
            throw new IllegalArgumentException("Invalid warehouse piece geometry");
        }
        setOrientation(null);
    }

    public BlockPos origin() { return origin; }
    public int turns() { return turns; }
    public int slot() { return slot; }
    public Palette palette() { return palette; }

    public BlockPos worldPosition(int x, int y, int z) {
        var rotated = WarehouseGeometry.rotate(new WarehouseGeometry.Cell(x, y, z), turns);
        return origin.offset(rotated.x(), rotated.y(), rotated.z());
    }

    public static BoundingBox bounds(BlockPos origin, int turns) {
        var box = new BoundingBox(origin.getX(), origin.getY(), origin.getZ(), origin.getX() + 6, origin.getY() + 4, origin.getZ() + 6);
        for (int x = 2; x <= 4; x++) {
            var porch = WarehouseGeometry.rotate(new WarehouseGeometry.Cell(x, 0, -1), turns);
            box = BoundingBox.encapsulating(box, new BoundingBox(origin.offset(porch.x(), porch.y(), porch.z())));
        }
        return box;
    }

    @Override protected void addAdditionalSaveData(StructurePieceSerializationContext context, CompoundTag tag) {
        tag.putInt("aulVersion", FORMAT_VERSION);
        tag.putInt("floorX", origin.getX()); tag.putInt("floorY", origin.getY()); tag.putInt("floorZ", origin.getZ());
        tag.putInt("turns", turns); tag.putInt("slot", slot); tag.putString("palette", palette.name());
    }

    @Override public void move(int x, int y, int z) {
        super.move(x, y, z);
        origin = origin.offset(x, y, z);
    }

    /**
     * В 1.21.11 метод вызывает только Beardifier. Склад не выравнивает рельеф: иначе ванильные дороги
     * и поля TERRAIN_MATCHING рядом смещаются по высоте. Опору даёт собственный фундамент, проход к дороге — планировщик.
     */
    @Override public boolean isCloseToChunk(ChunkPos chunk, int range) { return false; }

    @Override public void postProcess(WorldGenLevel level, StructureManager structures, ChunkGenerator generator,
                                      RandomSource random, BoundingBox clip, ChunkPos chunk, BlockPos pivot) {
        for (int x = 0; x < 7; x++) for (int z = 0; z < 7; z++) {
            for (int y = 0; y < 5; y++) put(level, clip, worldPosition(x, y, z), state(x, y, z));
            foundation(level, clip, x, z);
        }
        for (int x = 2; x <= 4; x++) {
            put(level, clip, worldPosition(x, 0, -1), palette.floor());
            for (int y = 1; y <= 3; y++) put(level, clip, worldPosition(x, y, -1), Blocks.AIR.defaultBlockState());
            foundation(level, clip, x, -1);
        }
    }

    private BlockState state(int x, int y, int z) {
        if (y == 0) return palette.floor();
        if (y == 4) return Blocks.GLASS.defaultBlockState();
        if (x == 0 || x == 6 || z == 0 || z == 6) {
            return x == 3 && z == 0 && y <= 2 ? Blocks.AIR.defaultBlockState() : Blocks.GLASS.defaultBlockState();
        }
        if (x == 3 && y == 3 && z == 3) return Blocks.LANTERN.defaultBlockState().setValue(LanternBlock.HANGING, true);
        if (y == 1) for (var chest : WarehouseGeometry.chests(0)) {
            if (chest.cell().x() == x && chest.cell().z() == z) {
                var facing = chest.facing().rotate(turns);
                var direction = switch (facing) {
                    case NORTH -> Direction.NORTH; case EAST -> Direction.EAST; case SOUTH -> Direction.SOUTH; case WEST -> Direction.WEST;
                };
                return Blocks.CHEST.defaultBlockState().setValue(ChestBlock.FACING, direction)
                        .setValue(ChestBlock.TYPE, chest.left() ? ChestType.LEFT : ChestType.RIGHT);
            }
        }
        return Blocks.AIR.defaultBlockState();
    }

    private void foundation(WorldGenLevel level, BoundingBox clip, int x, int z) {
        for (int depth = 1; depth <= 8; depth++) {
            var position = worldPosition(x, -depth, z);
            if (!clip.isInside(position)) return;
            var existing = level.getBlockState(position);
            if (!existing.isAir() && !existing.canBeReplaced()) return;
            if (!existing.getFluidState().isEmpty()) return;
            put(level, clip, position, palette.foundation());
        }
    }

    private static void put(WorldGenLevel level, BoundingBox clip, BlockPos position, BlockState state) {
        if (!clip.isInside(position)) return;
        // Повтор генерации не очищает инвентари и не заменяет чужой block entity другим типом блока.
        var existing = level.getBlockState(position);
        if (level.getBlockEntity(position) != null && !existing.is(state.getBlock())) return;
        level.setBlock(position, state, 2);
    }

    public enum Palette {
        PLAINS, DESERT, SAVANNA, TAIGA, SNOWY;
        public BlockState floor() {
            return switch (this) {
                case PLAINS -> Blocks.OAK_PLANKS.defaultBlockState();
                case DESERT -> Blocks.SMOOTH_SANDSTONE.defaultBlockState();
                case SAVANNA -> Blocks.ACACIA_PLANKS.defaultBlockState();
                case TAIGA, SNOWY -> Blocks.SPRUCE_PLANKS.defaultBlockState();
            };
        }
        public BlockState foundation() { return (this == DESERT ? Blocks.SANDSTONE : Blocks.COBBLESTONE).defaultBlockState(); }
    }
}
