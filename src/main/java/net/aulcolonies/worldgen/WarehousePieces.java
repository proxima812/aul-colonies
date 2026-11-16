package net.aulcolonies.worldgen;

import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.levelgen.structure.pieces.StructurePieceType;

public final class WarehousePieces {
    public static final StructurePieceType GLASS_WAREHOUSE = (context, tag) -> new GlassWarehousePiece(tag);
    private WarehousePieces() {}

    public static void initialize() {
        Registry.register(BuiltInRegistries.STRUCTURE_PIECE, Identifier.fromNamespaceAndPath("aul_colonies", "glass_warehouse"), GLASS_WAREHOUSE);
    }
}
