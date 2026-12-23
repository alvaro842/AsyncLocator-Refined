package brightspark.asynclocator;

import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;

public class AsyncLocatorModFabric implements ModInitializer {
    @Override
    public void onInitialize() {
        AsyncLocatorConfigFabric.init();
        Registry.register(BuiltInRegistries.TICKET_TYPE, LocateChunkTickets.ID, LocateChunkTickets.TICKET_TYPE);

        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) ->
                AsyncLocatorCommands.register(dispatcher, AsyncLocatorConfigFabric::reload));

        ServerLifecycleEvents.SERVER_STARTING.register(server -> AsyncLocator.setupExecutorService());
        ServerLifecycleEvents.SERVER_STOPPING.register(server -> AsyncLocator.shutdownExecutorService());

        AsyncLocatorModCommon.printConfigs();
    }
}
