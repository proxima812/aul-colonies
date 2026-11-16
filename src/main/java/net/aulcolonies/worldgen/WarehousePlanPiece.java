package net.aulcolonies.worldgen;

import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.resources.Identifier;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.levelgen.structure.StructurePiece;
import net.minecraft.world.level.levelgen.structure.pieces.StructurePieceSerializationContext;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.UUID;

/** Сохранённое решение планировщика внутри native start. READY означает план трёх мест, а не проверку построенных сундуков. */
public final class WarehousePlanPiece extends StructurePiece {
    public static final int ALGORITHM_VERSION = 1;
    private final Identifier dimension;
    private final Identifier structure;
    private final ChunkPos startChunk;
    private final WarehousePlanner.Result result;

    public WarehousePlanPiece(BoundingBox center, Identifier dimension, Identifier structure, ChunkPos startChunk, WarehousePlanner.Result result) {
        super(WarehousePieces.WAREHOUSE_PLAN, 0, new BoundingBox(center.minX(), center.minY(), center.minZ(), center.maxX(), center.maxY(), center.maxZ()));
        this.dimension = dimension;
        this.structure = structure;
        this.startChunk = startChunk;
        this.result = result;
        setOrientation(null);
    }

    public WarehousePlanPiece(CompoundTag tag) {
        super(WarehousePieces.WAREHOUSE_PLAN, tag);
        if (tag.getIntOr("aulVersion", -1) != ALGORITHM_VERSION) throw new IllegalArgumentException("Unsupported warehouse plan format");
        dimension = Identifier.parse(tag.getString("dimension").orElseThrow());
        structure = Identifier.parse(tag.getString("structure").orElseThrow());
        startChunk = new ChunkPos(tag.getInt("startX").orElseThrow(), tag.getInt("startZ").orElseThrow());
        var sites = new ArrayList<WarehousePlanner.Site>();
        var list = tag.getList("sites").orElseThrow();
        for (int i = 0; i < list.size(); i++) {
            var site = list.getCompound(i).orElseThrow();
            int turns = site.getInt("turns").orElseThrow(), slot = site.getInt("slot").orElseThrow();
            if (turns < 0 || turns > 3 || slot != i) throw new IllegalArgumentException("Invalid warehouse plan slots");
            sites.add(new WarehousePlanner.Site(site.getInt("x").orElseThrow(), site.getInt("y").orElseThrow(), site.getInt("z").orElseThrow(), turns, slot));
        }
        var rejections = new EnumMap<WarehousePlanner.Reason, Integer>(WarehousePlanner.Reason.class);
        var rejected = tag.getCompound("rejections").orElseThrow();
        for (var reason : WarehousePlanner.Reason.values()) {
            int count = rejected.getIntOr(reason.name(), 0);
            if (count < 0) throw new IllegalArgumentException("Negative rejection count");
            if (count != 0) rejections.put(reason, count);
        }
        result = new WarehousePlanner.Result(sites, WarehousePlanner.Reason.valueOf(tag.getString("reason").orElseThrow()), rejections,
                bounded(tag, "candidates", WarehousePlanner.MAX_CANDIDATES), bounded(tag, "heightQueries", WarehousePlanner.MAX_HEIGHT_QUERIES),
                bounded(tag, "columnQueries", WarehousePlanner.MAX_COLUMN_QUERIES));
        if (!id().toString().equals(tag.getString("planId").orElseThrow())) throw new IllegalArgumentException("Invalid warehouse plan identity");
        setOrientation(null);
    }

    private static int bounded(CompoundTag tag, String key, int max) {
        int value = tag.getInt(key).orElseThrow();
        if (value < 0 || value > max) throw new IllegalArgumentException("Invalid warehouse plan counter: " + key);
        return value;
    }

    public UUID id() {
        return UUID.nameUUIDFromBytes((dimension + "|" + structure + "|" + startChunk.x + "|" + startChunk.z).getBytes(StandardCharsets.UTF_8));
    }
    public Identifier dimension() { return dimension; }
    public Identifier structure() { return structure; }
    public ChunkPos startChunk() { return startChunk; }
    public WarehousePlanner.Result result() { return result; }

    @Override protected void addAdditionalSaveData(StructurePieceSerializationContext context, CompoundTag tag) {
        tag.putInt("aulVersion", ALGORITHM_VERSION); tag.putString("planId", id().toString());
        tag.putString("dimension", dimension.toString()); tag.putString("structure", structure.toString());
        tag.putInt("startX", startChunk.x); tag.putInt("startZ", startChunk.z); tag.putString("reason", result.reason().name());
        tag.putInt("candidates", result.candidates()); tag.putInt("heightQueries", result.heightQueries()); tag.putInt("columnQueries", result.columnQueries());
        var rejections = new CompoundTag();
        result.rejections().forEach((reason, count) -> rejections.putInt(reason.name(), count));
        tag.put("rejections", rejections);
        var sites = new ListTag();
        for (var site : result.sites()) {
            var saved = new CompoundTag();
            saved.putInt("x", site.x()); saved.putInt("y", site.floorY()); saved.putInt("z", site.z());
            saved.putInt("turns", site.turns()); saved.putInt("slot", site.slot()); sites.add(saved);
        }
        tag.put("sites", sites);
    }

    // Метаданные не меняют блоки и не участвуют в beardifier / изменении рельефа.
    @Override public boolean isCloseToChunk(ChunkPos chunk, int range) { return false; }
    @Override public void postProcess(WorldGenLevel level, StructureManager structures, ChunkGenerator generator,
            RandomSource random, BoundingBox clip, ChunkPos chunk, BlockPos pivot) {}
}
