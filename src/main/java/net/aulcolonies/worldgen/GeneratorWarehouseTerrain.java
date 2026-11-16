package net.aulcolonies.worldgen;

import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.RandomState;

/** Только базовые данные генератора; не читает и не загружает чанки живого мира. */
public final class GeneratorWarehouseTerrain implements WarehousePlanner.Terrain {
    private final ChunkGenerator generator;
    private final LevelHeightAccessor height;
    private final RandomState random;

    public GeneratorWarehouseTerrain(ChunkGenerator generator, LevelHeightAccessor height, RandomState random) {
        this.generator = java.util.Objects.requireNonNull(generator);
        this.height = java.util.Objects.requireNonNull(height);
        this.random = java.util.Objects.requireNonNull(random);
    }

    @Override public WarehousePlanner.Height height(int x, int z) {
        return new WarehousePlanner.Height(generator.getBaseHeight(x, z, Heightmap.Types.WORLD_SURFACE_WG, height, random),
                generator.getBaseHeight(x, z, Heightmap.Types.OCEAN_FLOOR_WG, height, random));
    }

    @Override public boolean supportedDryColumn(int x, int z, int floorY, int roofY) {
        var column = generator.getBaseColumn(x, z, height, random);
        for (int y = floorY; y <= roofY; y++) if (!column.getBlock(y).getFluidState().isEmpty()) return false;
        for (int y = floorY - 1; y >= Math.max(minY(), floorY - 8); y--) {
            var state = column.getBlock(y);
            if (!state.getFluidState().isEmpty()) return false;
            if (!state.isAir() && !state.canBeReplaced()) return true;
        }
        return false;
    }

    @Override public int minY() { return height.getMinY(); }
    @Override public int maxY() { return height.getMaxY(); }
}
