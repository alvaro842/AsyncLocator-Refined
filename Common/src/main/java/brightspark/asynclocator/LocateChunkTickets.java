package brightspark.asynclocator;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ChunkLevel;
import net.minecraft.server.level.FullChunkStatus;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.status.ChunkStatus;

/**
 * Keeps a locate search's current chunk loaded. A search holds one chunk at a time, from its
 * request until the next request or the end of the search, which stops the chunk from expiring or
 * unloading while the search still reads it.
 */
public final class LocateChunkTickets {
    public static final ResourceLocation ID = ResourceLocation.fromNamespaceAndPath(ALConstants.MOD_ID, "locate");

    // Searches release it themselves. The timeout only cleans up after a release that never ran
    public static final TicketType TICKET_TYPE = new TicketType(1200L, false, TicketType.TicketUse.LOADING);

    /*
     * Several searches can hold the same chunk, but the ticket storage keeps one ticket per type and level.
     * Concurrentonly so reset is safe from any thread
     */
    private static final Map<Hold, Integer> HOLDERS = new ConcurrentHashMap<>();

    private LocateChunkTickets() {}

    static void reset() {
        HOLDERS.clear();
    }

    record Hold(ServerLevel level, ChunkPos pos, int radius) {
        Hold(ServerLevel level, ChunkPos pos, ChunkStatus status) {
            // The radius is negative for statuses below FULL
            this(level, pos, ChunkLevel.byStatus(FullChunkStatus.FULL) - ChunkLevel.byStatus(status));
        }

        void acquire() {
            HOLDERS.merge(this, 1, Integer::sum);
            addTicket();
        }

        void addTicket() {
            level.getChunkSource().addTicketWithRadius(TICKET_TYPE, pos, radius);
        }

        void dropTicket() {
            if (HOLDERS.getOrDefault(this, 0) <= 1) {
                level.getChunkSource().removeTicketWithRadius(TICKET_TYPE, pos, radius);
            }
        }

        void release() {
            boolean[] lastHolder = {false};
            HOLDERS.computeIfPresent(this, (hold, holders) -> {
                if (holders > 1) return holders - 1;
                lastHolder[0] = true;
                return null;
            });
            if (lastHolder[0]) {
                level.getChunkSource().removeTicketWithRadius(TICKET_TYPE, pos, radius);
            } else if (!HOLDERS.containsKey(this)) {
                /*
                 * Unknown hold (e.g after a reset): keep its ticket, maybe another search
                 * is using the chunk now. The timeout removes it if nobody does
                 */
                ALConstants.logDebug("Released an unknown hold on chunk {}: keeping its ticket", pos);
            }
        }
    }
}
