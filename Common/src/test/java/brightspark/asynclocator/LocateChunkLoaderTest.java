package brightspark.asynclocator;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import brightspark.asynclocator.LocateChunkLoader.ChunkTimeoutException;
import brightspark.asynclocator.LocateChunkLoader.Limits;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.server.level.ChunkResult;
import org.junit.jupiter.api.Test;

class LocateChunkLoaderTest {
    private static final Runnable NO_DROP = () -> {};
    private static final Limits THREE_ATTEMPTS = new Limits(3, 10_000, 20_000);

    @Test
    void chunkThatLostItsTicketIsRequestedAgainAndCountedAsRetried() {
        AtomicInteger requests = new AtomicInteger();
        LocateChunkLoader.Stats before = LocateChunkLoader.stats();

        String chunk = LocateChunkLoader.await(
                () -> CompletableFuture.completedFuture(
                        requests.incrementAndGet() == 1
                                ? ChunkResult.error("Unloaded chunk")
                                : ChunkResult.of("chunk")),
                NO_DROP,
                THREE_ATTEMPTS);

        assertEquals("chunk", chunk);
        assertEquals(2, requests.get());
        LocateChunkLoader.Stats after = LocateChunkLoader.stats();
        assertEquals(1, after.loaded() - before.loaded());
        assertEquals(1, after.retried() - before.retried());
        assertEquals(0, after.fallbacks() - before.fallbacks());
    }

    @Test
    void slowChunkLoadIsAwaitedWithoutUsingAttempts() {
        AtomicInteger requests = new AtomicInteger();
        CompletableFuture<ChunkResult<String>> load = new CompletableFuture<>();
        CompletableFuture.delayedExecutor(200, TimeUnit.MILLISECONDS)
                .execute(() -> load.complete(ChunkResult.of("chunk")));

        String chunk = LocateChunkLoader.await(
                () -> {
                    requests.incrementAndGet();
                    return load;
                },
                NO_DROP,
                new Limits(1, 10_000, 20_000));

        assertEquals("chunk", chunk);
        assertEquals(1, requests.get());
    }

    @Test
    void chunkThatNeverLoadsFallsBackAfterMaxAttemptsAndIsCounted() {
        AtomicInteger requests = new AtomicInteger();
        LocateChunkLoader.Stats before = LocateChunkLoader.stats();

        String chunk = LocateChunkLoader.await(
                () -> {
                    requests.incrementAndGet();
                    return CompletableFuture.completedFuture(ChunkResult.<String>error("Unloaded chunk"));
                },
                NO_DROP,
                THREE_ATTEMPTS);

        assertNull(chunk);
        assertEquals(3, requests.get());
        LocateChunkLoader.Stats after = LocateChunkLoader.stats();
        assertEquals(0, after.loaded() - before.loaded());
        assertEquals(1, after.fallbacks() - before.fallbacks());
    }

    @Test
    void lostChunkLoadIsRequestedAgainAfterDroppingItsTicket() {
        AtomicInteger requests = new AtomicInteger();
        AtomicInteger drops = new AtomicInteger();
        LocateChunkLoader.Stats before = LocateChunkLoader.stats();

        String chunk = LocateChunkLoader.await(
                () -> {
                    requests.incrementAndGet();
                    return drops.get() == 0
                            ? new CompletableFuture<>()
                            : CompletableFuture.completedFuture(ChunkResult.of("chunk"));
                },
                drops::incrementAndGet,
                new Limits(1, 50, 20_000));

        assertEquals("chunk", chunk);
        assertEquals(2, requests.get());
        assertEquals(1, LocateChunkLoader.stats().slow() - before.slow());
    }

    @Test
    void chunkThatNeverArrivesEndsTheSearchInsteadOfFallingBack() {
        LocateChunkLoader.Stats before = LocateChunkLoader.stats();

        assertThrows(
                ChunkTimeoutException.class,
                () -> LocateChunkLoader.await(
                        CompletableFuture<ChunkResult<String>>::new, NO_DROP, new Limits(3, 50, 200)));

        LocateChunkLoader.Stats after = LocateChunkLoader.stats();
        assertEquals(0, after.fallbacks() - before.fallbacks());
        assertEquals(1, after.slow() - before.slow());
    }

    @Test
    void interruptionStopsWaitingForChunkAndKeepsFlag() {
        Thread.currentThread().interrupt();
        try {
            assertThrows(
                    CancellationException.class,
                    () -> LocateChunkLoader.await(
                            CompletableFuture<ChunkResult<String>>::new, NO_DROP, THREE_ATTEMPTS));
            assertTrue(Thread.currentThread().isInterrupted(), "Cancellation must keep the interrupt flag");
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void interruptedSearchStopsBeforeRequestingChunk() {
        AtomicInteger requests = new AtomicInteger();
        Thread.currentThread().interrupt();
        try {
            assertThrows(
                    CancellationException.class,
                    () -> LocateCancellation.call(() -> LocateChunkLoader.await(
                            () -> {
                                requests.incrementAndGet();
                                return CompletableFuture.completedFuture(ChunkResult.of("chunk"));
                            },
                            NO_DROP,
                            THREE_ATTEMPTS)));
            assertEquals(0, requests.get());
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void failedChunkLoadPropagatesCause() {
        IllegalStateException failure = new IllegalStateException("generation failed");

        CompletionException thrown = assertThrows(
                CompletionException.class,
                () -> LocateChunkLoader.<String>await(
                        () -> CompletableFuture.failedFuture(failure), NO_DROP, THREE_ATTEMPTS));

        assertSame(failure, thrown.getCause());
    }
}
