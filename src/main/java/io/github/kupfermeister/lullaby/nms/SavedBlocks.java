package io.github.kupfermeister.lullaby.nms;

import ca.spottedleaf.moonrise.patches.chunk_system.io.MoonriseRegionFileIO;
import io.github.kupfermeister.lullaby.lua.Wire;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import net.minecraft.SharedConstants;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.Util;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.chunk.storage.SerializableChunkData;
import org.bukkit.Bukkit;
import org.bukkit.craftbukkit.CraftWorld;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.world.ChunkLoadEvent;
import org.bukkit.event.world.ChunkUnloadEvent;
import org.bukkit.event.world.WorldUnloadEvent;
import org.bukkit.plugin.Plugin;

/**
 * block_states( ): block states of any chunk, loaded or not (jft 2026-11-30). A loaded chunk is read live, as
 * block.state reads it. An unloaded one is read from its save without loading it into the world: vanilla's region file
 * reader (Paper's MoonriseRegionFileIO.loadDataAsync, which also gives a save that is still being written), then on
 * vanilla's background executor the data fixer if the chunk is from an older Minecraft (ChunkMap.upgradeChunkTag, which
 * vanilla runs there too) and vanilla's own block codec (PalettedContainerFactory.blockStatesContainerCodec) for each
 * section. Nothing is read by hand.
 *
 * <p>Results are always current: an unloaded chunk's save is what the world holds (a chunk is saved when it unloads),
 * a loaded one is read live, and when a job finishes every chunk that loaded meanwhile is read live too.
 *
 * <p>Cache: the last {@link #setCacheSize} read chunks (their block sections only), most recently used kept. A chunk
 * that loads or unloads, and every chunk of a world that unloads, leaves the cache (its save is about to change). Each
 * chunk is read once even if many jobs ask at the same time. The listeners exist from the first use on.
 *
 * <p>Threads: start, poll and the cache's bookkeeping on the main thread; reading on Paper's IO threads, decoding on
 * vanilla's background executor; the cache map and the in-flight map are guarded by this class's lock.
 */
public final class SavedBlocks {

    private SavedBlocks() {
    }

    /** A chunk that has no blocks to give: never saved (never generated) or not finished generating. */
    private static final PalettedContainer<?>[] NONE = new PalettedContainer<?>[0];

    private record Key(ResourceKey<Level> world, long chunk) {
    }

    /** One block_states( ) call: its world, the positions (x, y, z after each other) and the chunks it waits for. */
    private record Job(ResourceKey<Level> world, int[] xyz, Map<Long, CompletableFuture<PalettedContainer<?>[]>> waiting) {
    }

    private static final Object LOCK = new Object();
    private static int cacheSize = 256;
    private static final LinkedHashMap<Key, PalettedContainer<?>[]> CACHE = new LinkedHashMap<>(64, 0.75f, true);
    private static final Map<Key, CompletableFuture<PalettedContainer<?>[]>> READING = new HashMap<>();
    /** Each key's count of invalidations: a read that started before one isn't cached (it may be from before). */
    private static final Map<Key, Integer> CHANGES = new HashMap<>();
    private static final Map<Integer, Job> JOBS = new HashMap<>();
    private static int nextJob = 1;
    private static boolean listening;

    /** Config saved_block_cache: how many chunks stay in memory (0: none). */
    public static void setCacheSize(int chunks) {
        synchronized (LOCK) {
            cacheSize = Math.max(0, chunks);
            trim();
        }
    }

    private static void trim() {
        var it = CACHE.entrySet().iterator();
        while (CACHE.size() > cacheSize && it.hasNext()) {
            it.next();
            it.remove();
        }
    }

    /**
     * Starts reading: positions as x, y, z after each other. Gives the finished result (see {@link #poll}) if every
     * position could be answered now (loaded or cached chunks), else a job number to poll.
     */
    public static Object start(ResourceKey<Level> world, int[] xyz) {
        ServerLevel level = MinecraftServer.getServer().getLevel(world);
        // FORMAT: block_states( ) of a world that isn't loaded
        if (level == null) throw new IllegalArgumentException("block_states: the world isn't loaded");
        if (!listening) listen(org.bukkit.plugin.java.JavaPlugin.getProvidingPlugin(SavedBlocks.class));
        Job job = new Job(world, xyz, new HashMap<>());
        if (ready(level, job)) return finish(job);
        int id = nextJob++;
        JOBS.put(id, job);
        return id;
    }

    /** A job's result: null while it still reads, else the wire list (a block state id or false per position). */
    public static ByteBuffer poll(int id) {
        Job job = JOBS.get(id);
        // FORMAT: a block_states( ) job that doesn't exist (a reload in between)
        if (job == null) throw new IllegalStateException("block_states: this read is gone (the scripts reloaded)");
        ServerLevel level = MinecraftServer.getServer().getLevel(job.world());
        if (level != null && !ready(level, job)) return null;
        JOBS.remove(id);
        return finish(job);
    }

    /**
     * Whether every position can be answered now: its chunk is loaded (read live) or its saved blocks are here. A chunk
     * that is neither gets its read started (or joins one running), from the cache when it is there. Run again at each
     * poll, so a chunk that unloaded while the job waited is read from its save then.
     */
    private static boolean ready(ServerLevel level, Job job) {
        boolean all = true;
        int[] xyz = job.xyz();
        for (int i = 0; i + 2 < xyz.length; i += 3) {
            int y = xyz[i + 1];
            if (y < level.getMinY() || y > level.getMaxY()) continue;
            int cx = xyz[i] >> 4, cz = xyz[i + 2] >> 4;
            long chunk = ChunkPos.pack(cx, cz);
            if (level.getChunkSource().getChunkNow(cx, cz) != null) continue;
            CompletableFuture<PalettedContainer<?>[]> f = job.waiting().get(chunk);
            if (f == null) {
                Key key = new Key(job.world(), chunk);
                synchronized (LOCK) {
                    PalettedContainer<?>[] cached = CACHE.get(key);
                    if (cached != null) f = CompletableFuture.completedFuture(cached);
                    else f = READING.containsKey(key) ? READING.get(key) : read(level, key, cx, cz);
                }
                job.waiting().put(chunk, f);
            }
            if (!f.isDone()) all = false;
        }
        return all;
    }

    /** A reload: the old Lua state's jobs are dropped (the reads go on and fill the cache). */
    public static void forgetJobs() {
        JOBS.clear();
    }

    private static ByteBuffer finish(Job job) {
        ServerLevel level = MinecraftServer.getServer().getLevel(job.world());
        List<Object> out = new ArrayList<>(job.xyz().length / 3);
        int[] xyz = job.xyz();
        for (int i = 0; i + 2 < xyz.length; i += 3) {
            int id = level == null ? -1 : stateAt(level, job, xyz[i], xyz[i + 1], xyz[i + 2]);
            out.add(id < 0 ? Boolean.FALSE : (Object) (double) id);
        }
        return Wire.write(out);
    }

    private static int stateAt(ServerLevel level, Job job, int x, int y, int z) {
        if (y < level.getMinY() || y > level.getMaxY()) return -1;
        int cx = x >> 4, cz = z >> 4;
        LevelChunk live = level.getChunkSource().getChunkNow(cx, cz);
        if (live != null) return Block.getId(live.getBlockState(new net.minecraft.core.BlockPos(x, y, z)));
        CompletableFuture<PalettedContainer<?>[]> f = job.waiting().get(ChunkPos.pack(cx, cz));
        PalettedContainer<?>[] sections = f == null ? NONE : f.getNow(NONE); // ready( ) made one for every unloaded chunk
        if (sections.length == 0) return -1;
        int index = level.getSectionIndex(y);
        if (index < 0 || index >= sections.length || sections[index] == null) return Block.getId(net.minecraft.world.level.block.Blocks.AIR.defaultBlockState());
        return Block.getId((BlockState) sections[index].get(x & 15, y & 15, z & 15));
    }

    /** Starts one chunk's read (holding LOCK). */
    private static CompletableFuture<PalettedContainer<?>[]> read(ServerLevel level, Key key, int cx, int cz) {
        CompletableFuture<PalettedContainer<?>[]> future = new CompletableFuture<>();
        READING.put(key, future);
        int changesAtStart = CHANGES.getOrDefault(key, 0);
        MoonriseRegionFileIO.loadDataAsync(level, cx, cz, MoonriseRegionFileIO.RegionFileType.CHUNK_DATA, (tag, error) ->
                Util.backgroundExecutor().execute(() -> {
                    PalettedContainer<?>[] sections;
                    try {
                        sections = error != null ? NONE : decode(level, tag);
                    } catch (RuntimeException e) {
                        io.github.kupfermeister.lullaby.debug.SilentErrors.drop(e); // a broken chunk save: nil, as an unreadable chunk
                        sections = NONE;
                    }
                    synchronized (LOCK) {
                        READING.remove(key);
                        if (CHANGES.getOrDefault(key, 0) == changesAtStart && cacheSize > 0) {
                            CACHE.put(key, sections);
                            trim();
                        }
                    }
                    future.complete(sections);
                }), false);
        return future;
    }

    /** A chunk's save as its block sections (by section index; null: all air), or NONE. Background thread. */
    private static PalettedContainer<?>[] decode(ServerLevel level, CompoundTag tag) {
        if (tag == null) return NONE; // never generated
        if (NbtUtils.getDataVersion(tag, -1) < SharedConstants.getCurrentVersion().dataVersion().version()) {
            tag = level.getChunkSource().chunkMap.upgradeChunkTag(tag);
        }
        if (!SerializableChunkData.getChunkStatusFromTag(tag).isOrAfter(ChunkStatus.FULL)) return NONE;
        var codec = level.palettedContainerFactory().blockStatesContainerCodec();
        PalettedContainer<?>[] sections = new PalettedContainer<?>[level.getSectionsCount()];
        ListTag list = tag.getListOrEmpty(SerializableChunkData.SECTIONS_TAG);
        for (int i = 0; i < list.size(); i++) {
            CompoundTag section = list.getCompound(i).orElse(null);
            if (section == null) continue;
            int index = level.getSectionIndexFromSectionY(section.getByteOr("Y", (byte) 0));
            if (index < 0 || index >= sections.length) continue;
            CompoundTag states = section.getCompound("block_states").orElse(null);
            if (states == null) continue;
            sections[index] = codec.parse(NbtOps.INSTANCE, states).result().orElse(null);
        }
        return sections;
    }

    /** A chunk's save is about to change (it loads or unloads): it leaves the cache, a read now running isn't kept. */
    private static void changed(Key key) {
        synchronized (LOCK) {
            CACHE.remove(key);
            if (READING.containsKey(key)) CHANGES.merge(key, 1, Integer::sum);
            else CHANGES.remove(key);
        }
    }

    private static void listen(Plugin plugin) {
        listening = true;
        Listener listener = new Listener() {
        };
        var pm = Bukkit.getPluginManager();
        pm.registerEvent(ChunkLoadEvent.class, listener, EventPriority.MONITOR, (l, e) -> {
            if (e instanceof ChunkLoadEvent load) changed(key(load.getWorld(), load.getChunk().getX(), load.getChunk().getZ()));
        }, plugin);
        pm.registerEvent(ChunkUnloadEvent.class, listener, EventPriority.MONITOR, (l, e) -> {
            if (e instanceof ChunkUnloadEvent unload) changed(key(unload.getWorld(), unload.getChunk().getX(), unload.getChunk().getZ()));
        }, plugin);
        pm.registerEvent(WorldUnloadEvent.class, listener, EventPriority.MONITOR, (l, e) -> {
            if (!(e instanceof WorldUnloadEvent unload) || unload.isCancelled()) return;
            ResourceKey<Level> world = ((CraftWorld) unload.getWorld()).getHandle().dimension();
            List<Key> gone = new ArrayList<>();
            synchronized (LOCK) {
                for (Key k : CACHE.keySet()) if (k.world().equals(world)) gone.add(k);
                for (Key k : READING.keySet()) if (k.world().equals(world)) gone.add(k);
            }
            for (Key k : gone) changed(k);
        }, plugin);
    }

    private static Key key(org.bukkit.World world, int cx, int cz) {
        return new Key(((CraftWorld) world).getHandle().dimension(), ChunkPos.pack(cx, cz));
    }
}
