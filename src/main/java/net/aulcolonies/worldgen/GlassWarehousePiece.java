package net.aulcolonies.worldgen;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.LanternBlock;
import net.minecraft.world.level.block.RotatedPillarBlock;
import net.minecraft.world.level.block.SlabBlock;
import net.minecraft.world.level.block.StairBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.ChestType;
import net.minecraft.world.level.block.state.properties.Half;
import net.minecraft.world.level.block.state.properties.SlabType;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.levelgen.structure.StructurePiece;
import net.minecraft.world.level.levelgen.structure.pieces.StructurePieceSerializationContext;

/**
 * Один авторский склад. Участок 7×7 с крыльцом, сундуки и проход одинаковы во всех стилях;
 * стиль хранится в NBT куска, чтобы недогенерированные чанки старого старта достраивались прежним видом.
 */
public final class GlassWarehousePiece extends StructurePiece {
    public static final int FORMAT_VERSION = 1;
    private static final BlockState AIR = Blocks.AIR.defaultBlockState();
    private BlockPos origin;
    private final int turns;
    private final int slot;
    private final Palette palette;
    private final Style style;

    public GlassWarehousePiece(BlockPos origin, int turns, int slot, Palette palette) {
        this(origin, turns, slot, palette, Style.CURRENT);
    }

    public GlassWarehousePiece(BlockPos origin, int turns, int slot, Palette palette, Style style) {
        super(WarehousePieces.GLASS_WAREHOUSE, 0, bounds(origin, Math.floorMod(turns, 4), style, palette));
        this.origin = origin.immutable();
        this.turns = Math.floorMod(turns, 4);
        if (slot < 0 || slot > 2) throw new IllegalArgumentException("Warehouse slot must be 0..2");
        this.slot = slot;
        this.palette = java.util.Objects.requireNonNull(palette);
        this.style = java.util.Objects.requireNonNull(style);
        setOrientation(null);
    }

    public GlassWarehousePiece(CompoundTag tag) {
        super(WarehousePieces.GLASS_WAREHOUSE, tag);
        if (tag.getIntOr("aulVersion", -1) != FORMAT_VERSION) throw new IllegalArgumentException("Unsupported warehouse piece format");
        origin = new BlockPos(tag.getInt("floorX").orElseThrow(), tag.getInt("floorY").orElseThrow(), tag.getInt("floorZ").orElseThrow());
        turns = tag.getInt("turns").orElseThrow();
        slot = tag.getInt("slot").orElseThrow();
        palette = Palette.valueOf(tag.getString("palette").orElseThrow());
        // Куски, сохранённые до B2, не имеют ключа и остаются стеклянными.
        style = Style.byId(tag.getIntOr("style", Style.GLASS.id()));
        if (turns < 0 || turns > 3 || slot < 0 || slot > 2 || !boundingBox.equals(bounds(origin, turns, style, palette))) {
            throw new IllegalArgumentException("Invalid warehouse piece geometry");
        }
        setOrientation(null);
    }

    public BlockPos origin() { return origin; }
    public int turns() { return turns; }
    public int slot() { return slot; }
    public Palette palette() { return palette; }
    public Style style() { return style; }
    /** Верхний слой здания относительно пола. */
    public int top() { return top(style, palette); }

    public BlockPos worldPosition(int x, int y, int z) {
        var rotated = WarehouseGeometry.rotate(new WarehouseGeometry.Cell(x, y, z), turns);
        return origin.offset(rotated.x(), rotated.y(), rotated.z());
    }

    /** Рамка прежнего стеклянного склада (стиль {@link Style#GLASS}). */
    public static BoundingBox bounds(BlockPos origin, int turns) { return bounds(origin, turns, Style.GLASS, Palette.PLAINS); }

    /** Следы x/z одинаковы во всех стилях; двускатная крыша поднимает только верх рамки. */
    public static BoundingBox bounds(BlockPos origin, int turns, Style style, Palette palette) {
        var box = new BoundingBox(origin.getX(), origin.getY(), origin.getZ(), origin.getX() + 6, origin.getY() + top(style, palette), origin.getZ() + 6);
        for (int x = 2; x <= 4; x++) {
            var porch = WarehouseGeometry.rotate(new WarehouseGeometry.Cell(x, 0, -1), turns);
            box = BoundingBox.encapsulating(box, new BoundingBox(origin.offset(porch.x(), porch.y(), porch.z())));
        }
        return box;
    }

    private static int top(Style style, Palette palette) { return style == Style.TIMBER && !palette.flatRoof() ? 6 : 4; }

    @Override protected void addAdditionalSaveData(StructurePieceSerializationContext context, CompoundTag tag) {
        tag.putInt("aulVersion", FORMAT_VERSION);
        tag.putInt("floorX", origin.getX()); tag.putInt("floorY", origin.getY()); tag.putInt("floorZ", origin.getZ());
        tag.putInt("turns", turns); tag.putInt("slot", slot); tag.putString("palette", palette.name());
        if (style != Style.GLASS) tag.putInt("style", style.id());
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
        int top = top();
        for (int x = 0; x < 7; x++) for (int z = 0; z < 7; z++) {
            for (int y = 0; y <= top; y++) put(level, clip, worldPosition(x, y, z), expectedState(x, y, z));
            foundation(level, clip, x, z);
        }
        for (int x = 2; x <= 4; x++) {
            put(level, clip, worldPosition(x, 0, -1), palette.floor());
            for (int y = 1; y <= 3; y++) put(level, clip, worldPosition(x, y, -1), AIR);
            foundation(level, clip, x, -1);
        }
        // Навес над крыльцом и фонари у входа ставятся только как блоки: рельеф под навесом не срезается.
        if (style == Style.TIMBER) for (int x = 0; x < 7; x++) for (int y = 3; y <= top; y++) {
            var canopy = canopy(x, y);
            if (canopy != null) put(level, clip, worldPosition(x, y, -1), canopy);
        }
    }

    /** Ожидаемый блок здания в локальных координатах x/z 0–6, y 0–{@link #top()}; сундуки, проход и фонарь одинаковы во всех стилях. */
    public BlockState expectedState(int x, int y, int z) {
        return style == Style.GLASS ? glass(x, y, z) : timber(x, y, z);
    }

    private BlockState glass(int x, int y, int z) {
        if (y == 0) return palette.floor();
        if (y == 4) return Blocks.GLASS.defaultBlockState();
        if (x == 0 || x == 6 || z == 0 || z == 6) {
            return x == 3 && z == 0 && y <= 2 ? AIR : Blocks.GLASS.defaultBlockState();
        }
        return interior(x, y, z);
    }

    /**
     * Каменный цоколь, каркас из брёвен, светлые стены с окнами, двускатная крыша из ступенек с коньком
     * вдоль прохода и балкой под фонарём. Пустыня — плоская крыша с бортиком и световыми окнами, как у ванильных домов.
     */
    private BlockState timber(int x, int y, int z) {
        boolean flat = palette.flatRoof();
        boolean edgeX = x == 0 || x == 6, edgeZ = z == 0 || z == 6;
        int roofY = flat ? 4 : 3 + Math.min(x, 6 - x);
        if (y == 0) return (edgeX || edgeZ) && !(x == 3 && z == 0) ? palette.plinth() : palette.floor();
        if (y > roofY) return AIR;
        if (y == roofY) return flat ? flatRoof(x, z, edgeX || edgeZ) : roof(x);
        if (!edgeX && !edgeZ) return x == 3 && y == 4 ? frame(Direction.Axis.Z) : interior(x, y, z);
        boolean post = edgeX && (edgeZ || z == 3) || x == 3 && z == 6;
        if (y <= 2 || flat) {
            if (x == 3 && z == 0) return y <= 2 ? AIR : palette.lintel();
            if (post) return frame(Direction.Axis.Y);
            boolean window = y == 2 && (edgeX ? z != 3 : x == 2 || x == 4);
            return window ? Blocks.GLASS_PANE.defaultBlockState() : palette.wall();
        }
        // Фронтон торца: связующая балка, торец коньковой балки и чердачное окно.
        if (y == 3) return frame(Direction.Axis.X);
        if (x == 3) return y == 4 ? frame(Direction.Axis.Z) : Blocks.GLASS_PANE.defaultBlockState();
        return palette.wall();
    }

    private BlockState roof(int x) {
        if (x == 3) return palette.roofSlab().setValue(SlabBlock.TYPE, SlabType.BOTTOM);
        return palette.roofStairs().setValue(StairBlock.FACING, world(x < 3 ? WarehouseGeometry.Facing.EAST : WarehouseGeometry.Facing.WEST))
                .setValue(StairBlock.HALF, Half.BOTTOM);
    }

    private BlockState flatRoof(int x, int z, boolean edge) {
        if (edge) return palette.plinth();
        if ((x == 2 || x == 4) && (z == 2 || z == 4)) return Blocks.GLASS.defaultBlockState();
        return palette.wall();
    }

    /** Навес над крыльцом (локальный z = -1) в пределах прежней рамки участка; null — клетку не трогать. */
    private BlockState canopy(int x, int y) {
        if (y == 3 && (x == 1 || x == 5)) return Blocks.LANTERN.defaultBlockState().setValue(LanternBlock.HANGING, true);
        if (palette.flatRoof()) return y == 4 && x >= 1 && x <= 5 ? palette.roofSlab().setValue(SlabBlock.TYPE, SlabType.BOTTOM) : null;
        return y == 3 + Math.min(x, 6 - x) ? roof(x) : null;
    }

    private BlockState interior(int x, int y, int z) {
        if (x == 3 && y == 3 && z == 3) return Blocks.LANTERN.defaultBlockState().setValue(LanternBlock.HANGING, true);
        if (y == 1) for (var chest : WarehouseGeometry.chests(0)) {
            if (chest.cell().x() == x && chest.cell().z() == z) {
                return Blocks.CHEST.defaultBlockState().setValue(ChestBlock.FACING, world(chest.facing()))
                        .setValue(ChestBlock.TYPE, chest.left() ? ChestType.LEFT : ChestType.RIGHT);
            }
        }
        return AIR;
    }

    private Direction world(WarehouseGeometry.Facing local) { return Direction.valueOf(local.rotate(turns).name()); }

    private BlockState frame(Direction.Axis local) {
        var state = palette.frame();
        if (!state.hasProperty(RotatedPillarBlock.AXIS)) return state;
        var axis = local == Direction.Axis.Y || turns % 2 == 0 ? local : local == Direction.Axis.X ? Direction.Axis.Z : Direction.Axis.X;
        return state.setValue(RotatedPillarBlock.AXIS, axis);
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
        // Как ванильный StructurePiece.placeBlock: панели соединяются с соседями при завершении чанка.
        if (state.is(Blocks.GLASS_PANE)) level.getChunk(position).markPosForPostprocessing(position);
    }

    /** Внешний вид склада. Идентификатор хранится в NBT куска; отсутствие ключа означает {@link #GLASS}. */
    public enum Style {
        /** Исходная стеклянная коробка (до B2). */
        GLASS,
        /** Каркасный склад B2 в палитре биома. */
        TIMBER;
        public static final Style CURRENT = TIMBER;
        public int id() { return ordinal() + 1; }
        public static Style byId(int id) {
            if (id < 1 || id > values().length) throw new IllegalArgumentException("Unsupported warehouse style " + id);
            return values()[id - 1];
        }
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
        /** Плоская крыша вместо двускатной — как у ванильных пустынных домов. */
        public boolean flatRoof() { return this == DESERT; }
        BlockState plinth() { return pick(Blocks.COBBLESTONE, Blocks.CUT_SANDSTONE, Blocks.COBBLESTONE, Blocks.MOSSY_COBBLESTONE, Blocks.STONE_BRICKS); }
        BlockState frame() { return pick(Blocks.OAK_LOG, Blocks.CUT_SANDSTONE, Blocks.ACACIA_LOG, Blocks.SPRUCE_LOG, Blocks.SPRUCE_LOG); }
        BlockState wall() { return pick(Blocks.BIRCH_PLANKS, Blocks.SMOOTH_SANDSTONE, Blocks.WHITE_TERRACOTTA, Blocks.STRIPPED_SPRUCE_LOG, Blocks.SNOW_BLOCK); }
        BlockState lintel() { return this == DESERT ? Blocks.CHISELED_SANDSTONE.defaultBlockState() : frame(); }
        BlockState roofStairs() { return pick(Blocks.SPRUCE_STAIRS, Blocks.SMOOTH_SANDSTONE_STAIRS, Blocks.ACACIA_STAIRS, Blocks.SPRUCE_STAIRS, Blocks.SPRUCE_STAIRS); }
        BlockState roofSlab() { return pick(Blocks.SPRUCE_SLAB, Blocks.CUT_SANDSTONE_SLAB, Blocks.ACACIA_SLAB, Blocks.SPRUCE_SLAB, Blocks.SPRUCE_SLAB); }
        private BlockState pick(Block plains, Block desert, Block savanna, Block taiga, Block snowy) {
            return (switch (this) { case PLAINS -> plains; case DESERT -> desert; case SAVANNA -> savanna; case TAIGA -> taiga; case SNOWY -> snowy; })
                    .defaultBlockState();
        }
    }
}
