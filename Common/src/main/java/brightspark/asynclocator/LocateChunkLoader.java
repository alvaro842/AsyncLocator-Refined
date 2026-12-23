package brightspark.asynclocator;

import brightspark.asynclocator.LocateChunkTickets.Hold;
import brightspark.asynclocator.mixins.ServerChunkCacheInvoker;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Function;
import java.util.function.Supplier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.TickTask;
import net.minecraft.server.level.ChunkResult;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LevelReader;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import org.jetbrains.annotations.Nullable;

/**
 * Loads chunks for locate workers without blocking the server thread.
 * The wait happens on the worker, so the server tick keeps running while the chunk loads
 */
public final class LocateChunkLoader {
    static final int MAX_ATTEMPTS = 8;

    private static final ThreadLocal<Hold> HELD = new ThreadLocal<>();
    private static final LongAdder LOADED = new LongAdder();
    private static final LongAdder RETRIED = new LongAdder();
    private static final LongAdder FALLBACKS = new LongAdder();
    /**
     * Chunk load counters since the start.
     *
     * loaded: loaded by a locate worker,
     * retried: requested again because the chunk was unloaded before it was ready
     * fallbacks: chunks left to vanilla's blocking load after MAX_ATTEMPTS requests
     */
    public record Stats(long loaded, long retried, long fallbacks) {}

    private LocateChunkLoader() {}

    public static Stats stats() {
        return new Stats(LOADED.sum(), RETRIED.sum(), FALLBACKS.sum());
    }

    static void resetStats() {
        LOADED.reset();
        RETRIED.reset();
        FALLBACKS.reset();
    }

    // Returns null when the caller should use the vanilla path
    public static @Nullable ChunkAccess tryLoad(LevelReader level, int x, int z, ChunkStatus status) {
        if (!(level instanceof ServerLevel serverLevel) || !LocateCancellation.isActive()) return null;
        LocateCancellation.check();

        MinecraftServer server = serverLevel.getServer();
        Hold hold = new Hold(serverLevel, new ChunkPos(x, z), status);
        Hold previous = HELD.get();
        HELD.set(hold);
        // Acquire before releasing the previous one, because releasing first could drop its
        // ticket and reload it. Queued tasks run in order
        runOnServerThread(server, hold::acquire, "acquire the ticket of", hold);
        if (previous != null) runOnServerThread(server, previous::release, "release the ticket of", previous);

        ServerChunkCacheInvoker chunkCache = (ServerChunkCacheInvoker) serverLevel.getChunkSource();
        ChunkAccess chunk = await(
                () -> onServerThread(server, () -> {
                            hold.addTicket();
                            return chunkCache.asynclocator$getChunkFutureMainThread(x, z, status, true);
                        })
                        .thenCompose(Function.identity()),
                MAX_ATTEMPTS);
        if (chunk == null) {
            ALConstants.logDebug(
                    "Chunk [{}, {}] was not available after {} attempts: loading it on the server thread",
                    x,
                    z,
                    MAX_ATTEMPTS);
        }
        return chunk;
    }

    static void releaseHeldChunk() {
        Hold hold = HELD.get();
        if (hold == null) return;
        HELD.remove();
        runOnServerThread(hold.level().getServer(), hold::release, "release the ticket of", hold);
    }

    private static void runOnServerThread(MinecraftServer server, Runnable task, String action, Hold hold) {
        onServerThread(server, () -> {
                    task.run();
                    return null;
                })
                .exceptionally(throwable -> {
                    if (server.isRunning()) {
                        ALConstants.logError(throwable, "Failed to {} chunk {}", action, hold.pos());
                    } else {
                        ALConstants.logDebug("Failed to {} chunk {} while the server stops", action, hold.pos());
                    }
                    return null;
                });
    }

    /*
     * Always queues the task, unlike MinecraftServer#submit, which runs the task on the calling thread
     * once the server has stopped. Tasks run in the order they were queued
     */
    private static <T> CompletableFuture<T> onServerThread(MinecraftServer server, Supplier<T> task) {
        CompletableFuture<T> result = new CompletableFuture<>();
        server.schedule(new TickTask(server.getTickCount(), () -> {
            try {
                result.complete(task.get());
            } catch (Throwable throwable) {
                result.completeExceptionally(throwable);
            }
        }));
        return result;
    }

    static <T> @Nullable T await(Supplier<CompletableFuture<ChunkResult<T>>> request, int maxAttempts) {
        for (int attempt = 0; attempt < maxAttempts; attempt++) {
            LocateCancellation.check();
            if (attempt > 0) RETRIED.increment();
            T value = awaitResult(request.get()).orElse(null);
            if (value != null) {
                LOADED.increment();
                return value;
            }
        }
        FALLBACKS.increment();
        return null;
    }

    private static <T> ChunkResult<T> awaitResult(CompletableFuture<ChunkResult<T>> future) {
        try {
            return future.get();
        } catch (InterruptedException exception) {
            // get is interruptible, so cancelling the search also stops the wait
            Thread.currentThread().interrupt();
            throw new CancellationException("Locate search interrupted while waiting for a chunk");
        } catch (ExecutionException exception) {
            throw new CompletionException(exception.getCause());
        }
    }
}
