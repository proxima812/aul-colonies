package net.aulcolonies.integration.fabric;

import net.aulcolonies.command.AulCommands;
import net.aulcolonies.core.ModBootstrap;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerChunkEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents;
import net.fabricmc.fabric.api.event.player.PlayerBlockBreakEvents;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.Blocks;
import net.aulcolonies.citizen.CitizenRoles;
import net.minecraft.world.entity.Display;
import net.minecraft.server.level.FullChunkStatus;

public final class FabricEventHandlers {
    private FabricEventHandlers() {}

    public static void register(ModBootstrap bootstrap) {
        ServerLifecycleEvents.SERVER_STARTED.register(bootstrap::start);
        ServerLifecycleEvents.SERVER_STOPPED.register(bootstrap::stop);
        ServerChunkEvents.CHUNK_LOAD.register(bootstrap::chunkLoaded);
        ServerChunkEvents.CHUNK_UNLOAD.register(bootstrap::chunkUnloaded);
        // Полная выгрузка приходит позже потери доступности; учитываем обе границы.
        ServerChunkEvents.CHUNK_LEVEL_TYPE_CHANGE.register((level, chunk, previous, current) -> {
            if (current.isOrAfter(FullChunkStatus.FULL)) bootstrap.chunkLoaded(level, chunk);
            else bootstrap.chunkUnloaded(level, chunk);
        });
        ServerTickEvents.END_SERVER_TICK.register(bootstrap::tick);
        VillageSimulationAnchors.register(bootstrap);
        // Тег профессии не должен пережить жителя.
        ServerLivingEntityEvents.AFTER_DEATH.register((entity, source) -> {
            for (var passenger : java.util.List.copyOf(entity.getPassengers())) {
                if (passenger instanceof Display.TextDisplay text && text.getTags().contains(CitizenRoles.DISPLAY_MARKER)) text.discard();
            }
        });
        // Остальные виды разрушения контейнеров обнаруживаются при следующем обращении.
        PlayerBlockBreakEvents.AFTER.register((world, player, pos, state, blockEntity) -> {
            if (world instanceof ServerLevel level && state.is(Blocks.CHEST)) bootstrap.chestBroken(level, pos);
        });
        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) ->
                AulCommands.register(dispatcher, bootstrap));
    }
}
