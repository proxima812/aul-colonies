package net.aulcolonies;

import net.aulcolonies.config.ConfigLoader;
import net.aulcolonies.core.ModBootstrap;
import net.aulcolonies.core.ModConstants;
import net.aulcolonies.integration.fabric.FabricEventHandlers;
import net.aulcolonies.integration.fabric.ProtectedBlocks;
import net.aulcolonies.worldgen.WarehousePieces;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.SharedConstants;

import java.util.Objects;

public final class AulColoniesMod implements ModInitializer {
    private static ModBootstrap bootstrap;

    @Override
    public void onInitialize() {
        ModConstants.LOGGER.info("[AUL Colonies] Initializing mod...");
        WarehousePieces.initialize();
        ProtectedBlocks.initialize();
        net.aulcolonies.integration.fabric.VillageReputation.initialize();
        net.aulcolonies.integration.fabric.PlayerWork.initialize();
        net.aulcolonies.integration.fabric.VillageElections.initialize();
        net.aulcolonies.integration.fabric.VillageMembers.initialize();
        net.aulcolonies.integration.fabric.VillageTaxes.initialize();
        net.aulcolonies.integration.fabric.VillageCredit.initialize();
        net.aulcolonies.integration.fabric.VillageDistricts.initialize();
        net.aulcolonies.integration.fabric.VillageFounding.initialize();
        net.aulcolonies.integration.fabric.VillageSurvey.initialize();
        net.aulcolonies.integration.fabric.VillageStates.initialize();
        var loader = FabricLoader.getInstance();
        String version = loader.getModContainer(ModConstants.MOD_ID).orElseThrow()
                .getMetadata().getVersion().getFriendlyString();
        String minecraftVersion = SharedConstants.getCurrentVersion().name();
        var config = new ConfigLoader(loader.getConfigDir().resolve(ModConstants.MOD_ID + ".json"),
                message -> ModConstants.LOGGER.warn("[AUL Colonies] {}", message)).load();
        net.aulcolonies.construction.BlueprintLibrary.serverDirectory(
                loader.getConfigDir().resolve(ModConstants.MOD_ID).resolve(net.aulcolonies.construction.BlueprintLibrary.DIRECTORY));
        bootstrap = new ModBootstrap(config, version, minecraftVersion);
        FabricEventHandlers.register(bootstrap);
        ModConstants.LOGGER.info("[AUL Colonies] Minecraft: {}", minecraftVersion);
        ModConstants.LOGGER.info("[AUL Colonies] Version: {}", version);
        ModConstants.LOGGER.info("[AUL Colonies] Initialization completed.");
    }

    public static ModBootstrap bootstrap() {
        return Objects.requireNonNull(bootstrap, "AUL Colonies is not initialized");
    }
}
