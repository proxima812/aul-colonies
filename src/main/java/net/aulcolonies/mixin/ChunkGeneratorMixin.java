package net.aulcolonies.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.aulcolonies.AulColoniesMod;
import net.aulcolonies.worldgen.VillageWarehouseGeneration;
import net.minecraft.core.Holder;
import net.minecraft.core.RegistryAccess;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeSource;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.StructureStart;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplateManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

import java.util.function.Predicate;

/** Только создание новых стартов генератором чанков; сохранённые старты и /place сюда не попадают. */
@Mixin(ChunkGenerator.class)
abstract class ChunkGeneratorMixin {
    @WrapOperation(method = "tryGenerateStructure", at = @At(value = "INVOKE", target =
            "Lnet/minecraft/world/level/levelgen/structure/Structure;generate(Lnet/minecraft/core/Holder;Lnet/minecraft/resources/ResourceKey;Lnet/minecraft/core/RegistryAccess;Lnet/minecraft/world/level/chunk/ChunkGenerator;Lnet/minecraft/world/level/biome/BiomeSource;Lnet/minecraft/world/level/levelgen/RandomState;Lnet/minecraft/world/level/levelgen/structure/templatesystem/StructureTemplateManager;JLnet/minecraft/world/level/ChunkPos;ILnet/minecraft/world/level/LevelHeightAccessor;Ljava/util/function/Predicate;)Lnet/minecraft/world/level/levelgen/structure/StructureStart;"))
    private StructureStart aulColonies$addWarehouses(Structure structure, Holder<Structure> holder,
            ResourceKey<Level> dimension, RegistryAccess registries, ChunkGenerator generator,
            BiomeSource biomes, RandomState randomState, StructureTemplateManager templates, long seed,
            ChunkPos chunk, int references, LevelHeightAccessor height, Predicate<Holder<Biome>> validBiome,
            Operation<StructureStart> original) {
        var start = original.call(structure, holder, dimension, registries, generator, biomes,
                randomState, templates, seed, chunk, references, height, validBiome);
        return VillageWarehouseGeneration.augment(start, holder, dimension, generator, randomState, height,
                seed, AulColoniesMod.bootstrap().config());
    }
}
