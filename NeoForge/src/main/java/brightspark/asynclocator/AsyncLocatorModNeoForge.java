package brightspark.asynclocator;

import brightspark.asynclocator.gametest.AsyncLocatorNeoForgeGameTests;
import net.minecraft.core.registries.Registries;
import net.minecraft.server.level.TicketType;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.ModContainer;
import net.neoforged.fml.common.Mod;
import net.neoforged.fml.config.ModConfig;
import net.neoforged.fml.event.config.ModConfigEvent;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.RegisterCommandsEvent;
import net.neoforged.neoforge.event.server.ServerAboutToStartEvent;
import net.neoforged.neoforge.event.server.ServerStoppingEvent;
import net.neoforged.neoforge.registries.DeferredRegister;

@Mod(ALConstants.MOD_ID)
public class AsyncLocatorModNeoForge {
    private static final DeferredRegister<TicketType> TICKET_TYPES =
            DeferredRegister.create(Registries.TICKET_TYPE, ALConstants.MOD_ID);

    static {
        TICKET_TYPES.register(LocateChunkTickets.ID.getPath(), () -> LocateChunkTickets.TICKET_TYPE);
    }

    public AsyncLocatorModNeoForge(IEventBus modEventBus, ModContainer modContainer) {
        TICKET_TYPES.register(modEventBus);

        modContainer.registerConfig(
                ModConfig.Type.COMMON, AsyncLocatorConfigNeoForge.SPEC, ALConstants.MOD_ID + ".toml");

        modEventBus.addListener((ModConfigEvent.Loading event) -> {
            if (event.getConfig().getSpec() == AsyncLocatorConfigNeoForge.SPEC) {
                AsyncLocatorConfigNeoForge.setLoadedConfig(event.getConfig());
                AsyncLocatorConfigNeoForge.validateConfig();
                AsyncLocatorModCommon.printConfigs();
            }
        });

        // Note: no executor rebuild here - no config value affects the executor, and restarting it
        // would disrupt in-flight locate tasks
        modEventBus.addListener((ModConfigEvent.Reloading event) -> {
            if (event.getConfig().getSpec() == AsyncLocatorConfigNeoForge.SPEC) {
                AsyncLocatorConfigNeoForge.setLoadedConfig(event.getConfig());
                ALConstants.logInfo("Config reloaded");
                AsyncLocatorConfigNeoForge.validateConfig();
                AsyncLocator.updateLocateLimitsFromConfig();
                AsyncLocatorModCommon.printConfigs();
            }
        });

        modEventBus.addListener(AsyncLocatorNeoForgeGameTests::registerTestFunctions);
        modEventBus.addListener(AsyncLocatorNeoForgeGameTests::registerTestInstances);

        IEventBus neoforgeEventBus = NeoForge.EVENT_BUS;
        neoforgeEventBus.addListener((RegisterCommandsEvent event) ->
                AsyncLocatorCommands.register(event.getDispatcher(), AsyncLocatorConfigNeoForge::reload));
        neoforgeEventBus.addListener((ServerAboutToStartEvent event) -> AsyncLocator.setupExecutorService());
        neoforgeEventBus.addListener((ServerStoppingEvent event) -> AsyncLocator.shutdownExecutorService());
    }
}
