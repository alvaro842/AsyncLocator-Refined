package brightspark.asynclocator.logic;

import brightspark.asynclocator.ALConstants;
import brightspark.asynclocator.AsyncLocator;
import brightspark.asynclocator.mixins.MerchantMenuAccess;
import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.npc.AbstractVillager;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.MerchantMenu;
import net.minecraft.world.inventory.MerchantResultSlot;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.trading.MerchantOffer;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.saveddata.maps.MapDecorationType;
import net.minecraft.world.level.saveddata.maps.MapId;
import org.jetbrains.annotations.Nullable;

/**
 * Records the outcome of every pending map search by the tracking UUID
 * its copies carry in custom data. All methods run on the server thread. Only the preview
 * render task runs on the results thread, and it touches nothing but PREVIEWS and PREVIEW_RENDERS
 */
public final class PendingMaps {
    private static final long SEARCH_TIMEOUT_MINUTES = 10L;
    private static final long BUSY_RETRY_NANOS = TimeUnit.SECONDS.toNanos(30);
    private static final int OBSERVE_INTERVAL_TICKS = 10;
    private static final long MAX_RESULTS = 50_000; // ~100 bytes each one
    // A preview is only needed until the first copy of its map is finished
    private static final long MAX_PREVIEW_BYTES = 64L * 1024 * 1024;
    private static final long TIMEOUT_RETRY_NANOS = TimeUnit.MINUTES.toNanos(5);
    private static final int MAX_TIMEOUTS = 3;
    private static final Duration PREVIEW_LIFETIME = Duration.ofMinutes(10);
    private static final Failed FAILED = new Failed();

    public sealed interface Outcome permits Found, Failed, Busy {}

    public record Found(
            ResourceKey<Level> dimension,
            BlockPos pos,
            int scale,
            Holder<MapDecorationType> decoration,
            @Nullable MapId mapId)
            implements Outcome {}

    public record Failed() implements Outcome {}

    // Queue full, shut down or timed out: retry after retryAtNanos
    public record Busy(long retryAtNanos, int timeouts) implements Outcome {}

    public enum Resolution {
        WAITING,
        FINISHED,
        FAILED
    }

    private enum PreviewRender {
        RUNNING,
        FAILED
    }

    private static final Cache<UUID, Outcome> RESULTS =
            CacheBuilder.newBuilder().maximumSize(MAX_RESULTS).build();
    private static final Cache<UUID, MapPreview> PREVIEWS = CacheBuilder.newBuilder()
            .maximumWeight(MAX_PREVIEW_BYTES)
            .weigher((UUID id, MapPreview preview) -> preview.colors().length)
            .expireAfterWrite(PREVIEW_LIFETIME)
            .build();
    private static final Map<UUID, PreviewRender> PREVIEW_RENDERS = new ConcurrentHashMap<>();
    private static final Set<UUID> LIVE = ConcurrentHashMap.newKeySet();

    private PendingMaps() {}

    /**
     * The outcome is recorded before LIVE removal and before onResult so an observation
     * can never see the search dissapear without a result.
     */
    public static void track(
            ServerLevel level,
            UUID id,
            int scale,
            Holder<MapDecorationType> decoration,
            AsyncLocator.LocateTask<BlockPos> task,
            Consumer<@Nullable LocatedMap> onResult) {
        LIVE.add(id);
        task.withTimeout(SEARCH_TIMEOUT_MINUTES, TimeUnit.MINUTES)
                .thenApplyOffThread(pos -> LocatedMap.prepare(level, pos, scale))
                .handleOnServerThread((located, throwable) -> {
                    if (throwable != null && isRetryableRejection(throwable)) {
                        ALConstants.logDebug("Pending map locate was rejected - will retry on next observation");
                        RESULTS.put(id, new Busy(System.nanoTime() + BUSY_RETRY_NANOS, timeouts(id)));
                        LIVE.remove(id);
                        return;
                    }
                    boolean timedOut = throwable != null && AsyncLocator.isTimedOut(throwable);
                    if (timedOut) {
                        int timeouts = timeouts(id) + 1;
                        if (timeouts < MAX_TIMEOUTS) {
                            ALConstants.logInfo(
                                    "Search {} of {} for pending map {} timed out - will retry later",
                                    timeouts,
                                    MAX_TIMEOUTS,
                                    id);
                            RESULTS.put(id, new Busy(System.nanoTime() + TIMEOUT_RETRY_NANOS, timeouts));
                            LIVE.remove(id);
                            return;
                        }
                        ALConstants.logWarn(
                                "Giving up on pending map {}: its search timed out {} times", id, MAX_TIMEOUTS);
                    }
                    if (throwable != null && !timedOut) {
                        ALConstants.logError(throwable, "Pending map locate failed");
                    }
                    if (throwable == null && located != null) {
                        RESULTS.put(id, new Found(level.dimension(), located.pos(), scale, decoration, null));
                        if (located.preview() != null) PREVIEWS.put(id, located.preview());
                    } else {
                        RESULTS.put(id, FAILED);
                    }
                    LIVE.remove(id);
                    onResult.accept(throwable == null ? located : null);
                });
    }

    private static int timeouts(UUID id) {
        return RESULTS.getIfPresent(id) instanceof Busy busy ? busy.timeouts() : 0;
    }

    public static void reset() {
        RESULTS.invalidateAll();
        PREVIEWS.invalidateAll();
        PREVIEW_RENDERS.clear();
        LIVE.clear();
    }

    static @Nullable MapId finishedMapId(UUID id, ServerLevel level) {
        if (RESULTS.getIfPresent(id) instanceof Found found
                && found.mapId() != null
                && level.getMapData(found.mapId()) != null) {
            return found.mapId();
        }
        return null;
    }

    // Later copies share this map id, so the preview is no longer needed
    static void recordMapId(UUID id, MapId mapId) {
        if (RESULTS.getIfPresent(id) instanceof Found found) {
            RESULTS.put(id, new Found(found.dimension(), found.pos(), found.scale(), found.decoration(), mapId));
        }
        PREVIEWS.invalidate(id);
    }

    public static Resolution resolve(ItemStack stack, MinecraftServer server) {
        UUID id = CommonLogic.getTrackingUUID(stack);
        // Legacy pending maps carry no tracking id
        if (id == null) return Resolution.FAILED;
        Outcome outcome = RESULTS.getIfPresent(id);
        if (outcome instanceof Found found) {
            ServerLevel level = server.getLevel(found.dimension());
            if (level == null) return Resolution.FAILED;
            return finish(stack, id, level, found);
        }
        if (outcome instanceof Failed) return Resolution.FAILED;
        if (LIVE.contains(id)) return Resolution.WAITING;
        if (outcome instanceof Busy busy && System.nanoTime() < busy.retryAtNanos()) return Resolution.WAITING;
        // If the search is gone, rerun it from the settings stored on the item
        MapSearch search = MapSearch.read(stack);
        ServerLevel level = search == null ? null : server.getLevel(search.dimension());
        if (level == null) {
            ALConstants.logInfo("Pending map {} has no usable search settings - giving up", id);
            return Resolution.FAILED;
        }
        ALConstants.logInfo("Relaunching search for orphaned pending map {}", id);
        track(
                level,
                id,
                search.zoom(),
                search.decoration(),
                AsyncLocator.locate(level, search.structures(), search.origin(), search.radius(), search.skipKnown()),
                located -> {});
        return Resolution.WAITING;
    }

    /**
     * Finishing a map copy no longer renders the biome preview on the server thread. It reuses the map
     * ID from an earlier copy or the cached preview, and otherwise renders the preview off-thread
     * and waits. If that render fails, it falls back to vanilla rendering.
     */
    private static Resolution finish(ItemStack stack, UUID id, ServerLevel level, Found found) {
        MapPreview preview = null;
        if (finishedMapId(id, level) == null) {
            preview = PREVIEWS.getIfPresent(id);
            if (preview == null && PREVIEW_RENDERS.remove(id, PreviewRender.FAILED)) {
                ALConstants.logDebug("Off-thread preview for pending map {} failed: rendering it in vanilla", id);
            } else if (preview == null) {
                if (PREVIEW_RENDERS.putIfAbsent(id, PreviewRender.RUNNING) == null) {
                    renderPreviewOffThread(id, level, found);
                }
                return Resolution.WAITING;
            }
        }
        CommonLogic.finalizeMap(stack, level, found.pos(), found.scale(), found.decoration(), null, preview);
        return Resolution.FINISHED;
    }

    private static void renderPreviewOffThread(UUID id, ServerLevel level, Found found) {
        try {
            AsyncLocator.executeResultTask(() -> {
                MapPreview preview = null;
                try {
                    preview = MapPreview.tryRender(level, found.pos(), found.scale());
                } finally {
                    if (preview != null) {
                        PREVIEWS.put(id, preview);
                        PREVIEW_RENDERS.remove(id);
                    } else {
                        PREVIEW_RENDERS.put(id, PreviewRender.FAILED);
                    }
                }
            });
        } catch (RejectedExecutionException exception) {
            PREVIEW_RENDERS.put(id, PreviewRender.FAILED);
        }
    }

    private static boolean isRetryableRejection(Throwable throwable) {
        Throwable cause = AsyncLocator.unwrap(throwable);
        return cause instanceof RejectedExecutionException || cause instanceof CancellationException;
    }

    public static void onPlayerTick(ServerPlayer player) {
        if (player.tickCount % OBSERVE_INTERVAL_TICKS == 0) {
            observe(player, player.containerMenu);
        }
    }

    /**
     * Resolves every pending map in the menu (its slots include the player inventory)
     * and the offers of the villager in a trading menu
     */
    public static void observe(ServerPlayer player, AbstractContainerMenu menu) {
        MinecraftServer server = player.level().getServer();
        for (Slot slot : menu.slots) {
            if (slot instanceof MerchantResultSlot) continue;
            ItemStack stack = slot.getItem();
            if (!stack.is(Items.FILLED_MAP) || !CommonLogic.isEmptyPendingMap(stack)) continue;
            switch (resolve(stack, server)) {
                case FINISHED -> slot.setChanged();
                case FAILED -> slot.set(new ItemStack(Items.MAP, stack.getCount()));
                case WAITING -> {}
            }
        }

        if (!(menu instanceof MerchantMenu merchantMenu)
                || !(((MerchantMenuAccess) merchantMenu).asyncLocator$getTrader()
                        instanceof AbstractVillager villager)) {
            return;
        }
        boolean changed = false;
        for (MerchantOffer offer : new ArrayList<>(villager.getOffers())) {
            ItemStack result = offer.getResult();
            if (!CommonLogic.isEmptyPendingMap(result)) continue;
            switch (resolve(result, server)) {
                case FINISHED -> changed = true;
                case FAILED -> {
                    MerchantLogic.invalidateMap(villager, result);
                    changed = true;
                }
                case WAITING -> {}
            }
        }
        if (changed) {
            ((MerchantMenuAccess) merchantMenu).asyncLocator$getTradeContainer().updateSellItem();
            MerchantLogic.sendOffersToTradingPlayer(villager);
        }
    }
}
