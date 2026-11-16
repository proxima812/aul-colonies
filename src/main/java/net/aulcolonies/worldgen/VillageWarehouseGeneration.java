package net.aulcolonies.worldgen;

import net.aulcolonies.config.AulConfig;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.tags.TagKey;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.structure.PoolElementStructurePiece;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.StructurePiece;
import net.minecraft.world.level.levelgen.structure.StructureStart;
import net.minecraft.world.level.levelgen.structure.pieces.PiecesContainer;
import net.minecraft.world.level.levelgen.structure.structures.JigsawStructure;
import net.minecraft.world.level.levelgen.structure.pools.StructureTemplatePool;

import java.util.ArrayList;
import java.util.Locale;

/** Не обращается к серверной сессии, SavedData или загруженным чанкам: вызов допустим на worldgen-потоке. */
public final class VillageWarehouseGeneration {
    public static final TagKey<Structure> ELIGIBLE = TagKey.create(Registries.STRUCTURE,
            Identifier.fromNamespaceAndPath("aul_colonies", "has_glass_warehouses"));
    private VillageWarehouseGeneration() {}

    public static StructureStart augment(StructureStart start, Holder<Structure> holder, ResourceKey<Level> dimension,
            ChunkGenerator generator, RandomState random, LevelHeightAccessor height, long seed, AulConfig config) {
        if (!config.general().enabled() || !config.worldGeneration().glassWarehouses() || !start.isValid()
                || !(start.getStructure() instanceof JigsawStructure) || !holder.is(ELIGIBLE)
                || start.getPieces().stream().anyMatch(piece -> piece instanceof WarehousePlanPiece || piece instanceof GlassWarehousePiece)) {
            return start;
        }
        var id = holder.unwrapKey().orElseThrow().identifier();
        if (!id.getNamespace().equals("minecraft") || !id.getPath().startsWith("village_")) return start;
        GlassWarehousePiece.Palette palette;
        try { palette = GlassWarehousePiece.Palette.valueOf(id.getPath().substring(8).toUpperCase(Locale.ROOT)); }
        catch (IllegalArgumentException e) { return start; }
        var existing = start.getPieces().stream().map(piece -> {
            var b = piece.getBoundingBox();
            boolean road = piece instanceof PoolElementStructurePiece pool
                    && pool.getElement().getProjection() == StructureTemplatePool.Projection.TERRAIN_MATCHING;
            return new WarehousePlanner.Existing(new WarehousePlanner.Box(b.minX(), b.minY(), b.minZ(), b.maxX(), b.maxY(), b.maxZ()), road);
        }).toList();
        var center = start.getPieces().getFirst().getBoundingBox().getCenter();
        var chunk = start.getChunkPos();
        var result = WarehousePlanner.plan(seed, chunk.x, chunk.z, center.getX(), center.getZ(), existing,
                new GeneratorWarehouseTerrain(generator, height, random));
        var pieces = new ArrayList<StructurePiece>(start.getPieces());
        for (var site : result.sites()) pieces.add(new GlassWarehousePiece(
                new BlockPos(site.x(), site.floorY(), site.z()), site.turns(), site.slot(), palette));
        pieces.add(new WarehousePlanPiece(start.getPieces().getFirst().getBoundingBox(), dimension.identifier(), id, chunk, result));
        return new StructureStart(start.getStructure(), chunk, start.getReferences(), new PiecesContainer(pieces));
    }
}
