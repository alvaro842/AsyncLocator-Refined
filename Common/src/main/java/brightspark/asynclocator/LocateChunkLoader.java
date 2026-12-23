package brightspark.asynclocator;

import brightspark.asynclocator.LocateChunkTickets.Hold;
import brightspark.asynclocator.mixins.ServerChunkCacheInvoker;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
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

    /*
     * A busy chunk system can make a chunk wait well over a minute to deliver, so the limit
     * is long. Its only purpose is to avoid a chunk that never arrives from holding a
     * search slot forever. It applies to one chunk, not the whole search.
     */
    static final Limits LIMITS = new Limits(MAX_ATTEMPTS, TimeUnit.SECONDS.toMillis(60), TimeUnit.MINUTES.toMillis(4));

    // Lets the chunk system see the ticket go before it is added back. Without a pause both changes cancel out
    private static final long TICKET_DROP_PAUSE_MILLIS = 250L;

    private static final ThreadLocal<Hold> HELD = new ThreadLocal<>();
    private static final LongAdder LOADED = new LongAdder();
    private static final LongAdder RETRIED = new LongAdder();
    private static final LongAdder FALLBACKS = new LongAdder();
    private static final LongAdder SLOW = new LongAdder();

    record Limits(int maxAttempts, long renewAfterMillis, long timeoutMillis) {}

    public static final class ChunkTimeoutException extends RuntimeException {
        ChunkTimeoutException(long timeoutMillis) {
            super("A chunk needed by the search did not load within " + timeoutMillis / 1000 + "s");
        }
    }

    /**
     * Chunk load counters since the start.
     *
     * loaded: loaded by a locate worker,
     * retried: requested again because the chunk was unloaded before it was ready
     * fallbacks: chunks left to vanilla's blocking load after MAX_ATTEMPTS requests
     * slow: chunks slow enough to need a new ticket.
     */
    public record Stats(long loaded, long retried, long fallbacks, long slow) {}

    private LocateChunkLoader() {}

    public static Stats stats() {
        return new Stats(LOADED.sum(), RETRIED.sum(), FALLBACKS.sum(), SLOW.sum());
    }

    static void resetStats() {
        LOADED.reset();
        RETRIED.reset();
        FALLBACKS.reset();
        SLOW.reset();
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
                () -> dropTicket(server, hold),
                LIMITS);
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

    /*
     * The next request adds the ticket again, so the chunk system starts over if it lost the load. It mustn't wait
     * for the server thread. The time limit must also hold while the server is frozen
     */
    private static void dropTicket(MinecraftServer server, Hold hold) {
        runOnServerThread(server, hold::dropTicket, "drop the ticket of", hold);
        try {
            Thread.sleep(TICKET_DROP_PAUSE_MILLIS);
        } catch (InterruptedException exception) {
            throw interrupted();
        }
    }

    static <T> @Nullable T await(
            Supplier<CompletableFuture<ChunkResult<T>>> request, Runnable dropTicket, Limits limits) {
        long start = System.nanoTime();
        boolean slow = false;
        for (int attempt = 0; attempt < limits.maxAttempts(); attempt++) {
            LocateCancellation.check();
            if (attempt > 0) RETRIED.increment();
            CompletableFuture<ChunkResult<T>> future = request.get();
            ChunkResult<T> result;
            while ((result = awaitResult(future, remainingMillis(start, limits))) == null) {
                if (!slow) SLOW.increment();
                slow = true;
                if (elapsedMillis(start) >= limits.timeoutMillis()) {
                    throw new ChunkTimeoutException(limits.timeoutMillis());
                }
                dropTicket.run();
                future = request.get();
            }
            T value = result.orElse(null);
            if (value != null) {
                LOADED.increment();
                return value;
            }
        }
        FALLBACKS.increment();
        return null;
    }

    private static long elapsedMillis(long startNanos) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
    }

    private static long remainingMillis(long startNanos, Limits limits) {
        return Math.clamp(limits.timeoutMillis() - elapsedMillis(startNanos), 0, limits.renewAfterMillis());
    }

    private static <T> @Nullable ChunkResult<T> awaitResult(CompletableFuture<ChunkResult<T>> future, long waitMillis) {
        try {
            return future.get(waitMillis, TimeUnit.MILLISECONDS);
        } catch (TimeoutException exception) {
            return null;
        } catch (InterruptedException exception) {
            throw interrupted();
        } catch (ExecutionException exception) {
            throw new CompletionException(exception.getCause());
        }
    }

    private static CancellationException interrupted() {
        Thread.currentThread().interrupt();
        return new CancellationException("Locate search interrupted while waiting for a chunk");
    }
}
