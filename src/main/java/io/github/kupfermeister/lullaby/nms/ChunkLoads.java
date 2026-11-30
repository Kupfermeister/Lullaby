package io.github.kupfermeister.lullaby.nms;

import ca.spottedleaf.concurrentutil.util.Priority;
import ca.spottedleaf.moonrise.patches.chunk_system.level.ChunkSystemServerLevel;
import ca.spottedleaf.moonrise.patches.chunk_system.scheduling.ChunkHolderManager;
import ca.spottedleaf.moonrise.patches.chunk_system.ticket.ChunkSystemTicketType;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ChunkLevel;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.status.ChunkStatus;

/**
 * modify_chunk{ loaded = } (jft 2026-11-30): keeps a chunk loaded WITHOUT it ticking, and never generates one. Unlike
 * force_loaded (vanilla's FORCED ticket: the chunk ticks, mobs move, crops grow, redstone runs), this holds the chunk
 * with a ticket that only loads: Lullaby's own ticket type, made the way Paper's chunk system makes its own
 * (ChunkSystemTicketType.create) with vanilla's FLAG_LOADING and without FLAG_SIMULATION, at vanilla's FULL level. So
 * the chunk is there to read and change, and nothing in it moves.
 *
 * <p>Loading: Paper's chunk loader with generation off (ChunkTaskScheduler.scheduleChunkLoad with gen = false): a chunk
 * whose save isn't a finished chunk gives null and nothing is generated. When it is loaded, Lullaby's ticket goes on it
 * in the loader's callback (the loader's own ticket still holds it then). The answer comes back as a job Lua checks each
 * tick (as copy_world{ }). Not saved: the tickets end with a reload or a stop, and when the chunk's world unloads.
 * Main thread (Paper calls the loader's callback there).
 */
public final class ChunkLoads {

    private ChunkLoads() {
    }

    /** Lullaby's load-only ticket; one per chunk (identifier 0). Not registered, so not saved, as Paper's own. */
    private static final TicketType LOAD = ChunkSystemTicketType.create("lullaby:load", Long::compareTo, TicketType.NO_TIMEOUT,
            TicketType.FLAG_LOADING);
    private static final Long ID = 0L;
    private static final int LEVEL = ChunkLevel.byStatus(ChunkStatus.FULL);

    private record Key(ResourceKey<Level> world, long chunk) {
    }

    private static final Set<Key> HELD = new HashSet<>();
    /** Chunks a script wants held: a load that finishes after loaded = false (or a reload) doesn't hold it. */
    private static final Set<Key> WANTED = new HashSet<>();
    private static final Map<Integer, Boolean> DONE = new HashMap<>(); // job -> its answer (absent: still loading)
    private static final Set<Integer> RUNNING = new HashSet<>();
    private static int nextJob = 1;

    private static ChunkHolderManager holders(ServerLevel level) {
        return ((ChunkSystemServerLevel) level).moonrise$getChunkTaskScheduler().chunkHolderManager;
    }

    /**
     * loaded = true: Boolean.TRUE if the chunk is loaded now (the ticket is on it), else a job number whose answer is
     * true (loaded and held) or false (never generated or not finished, so nothing was loaded).
     */
    public static Object hold(ServerLevel level, int x, int z) {
        Key key = new Key(level.dimension(), ChunkPos.pack(x, z));
        WANTED.add(key);
        if (level.getChunkSource().getChunkNow(x, z) != null) {
            ticket(level, key, x, z);
            return Boolean.TRUE;
        }
        int job = nextJob++;
        RUNNING.add(job);
        ((ChunkSystemServerLevel) level).moonrise$getChunkTaskScheduler().scheduleChunkLoad(x, z, false, ChunkStatus.FULL,
                true, Priority.NORMAL, chunk -> {
                    boolean loaded = chunk != null && WANTED.contains(key);
                    if (loaded) ticket(level, key, x, z);
                    if (RUNNING.remove(job)) DONE.put(job, chunk != null);
                });
        return job;
    }

    private static void ticket(ServerLevel level, Key key, int x, int z) {
        HELD.add(key);
        holders(level).addTicketAtLevel(LOAD, x, z, LEVEL, ID); // a second add of the same ticket does nothing (also safe after the world reloaded)
    }

    /** loaded = false: Lullaby lets go (the chunk unloads unless something else keeps it). */
    public static void release(ServerLevel level, int x, int z) {
        Key key = new Key(level.dimension(), ChunkPos.pack(x, z));
        WANTED.remove(key);
        if (HELD.remove(key)) holders(level).removeTicketAtLevel(LOAD, x, z, LEVEL, ID);
    }

    /** A job's answer: null while it loads. */
    public static Boolean job(int id) {
        return DONE.remove(id);
    }

    /** A reload or a stop: every chunk Lullaby holds is let go; loads still running won't hold theirs. */
    public static void releaseAll() {
        MinecraftServer server = MinecraftServer.getServer();
        for (Key key : HELD) {
            ServerLevel level = server.getLevel(key.world());
            if (level != null) holders(level).removeTicketAtLevel(LOAD, (int) key.chunk(), (int) (key.chunk() >>> 32), LEVEL, ID);
        }
        HELD.clear();
        WANTED.clear();
        RUNNING.clear();
        DONE.clear();
    }
}
