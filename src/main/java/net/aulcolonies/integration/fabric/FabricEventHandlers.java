package net.aulcolonies.integration.fabric;

import net.aulcolonies.command.AulCommands;
import net.aulcolonies.core.ModBootstrap;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;

public final class FabricEventHandlers {
    private FabricEventHandlers() {}

    public static void register(ModBootstrap bootstrap) {
        ServerLifecycleEvents.SERVER_STARTING.register(bootstrap::start);
        ServerLifecycleEvents.SERVER_STOPPED.register(bootstrap::stop);
        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) ->
                AulCommands.register(dispatcher, bootstrap));
    }
}
