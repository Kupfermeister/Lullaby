package io.github.kupfermeister.lullaby.nms;

import io.netty.buffer.Unpooled;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.IntFunction;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.syncher.SynchedEntityData;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Property;
import org.bukkit.Bukkit;
import org.bukkit.NamespacedKey;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.world.ChunkLoadEvent;
import org.bukkit.event.world.ChunkUnloadEvent;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.Plugin;

/**
 * Changed named entities of blocks ({@code modify_entity{ }} on a block_part): the entities register_block{ } shows at each block
 * are only in the players' games, so a change is kept here per block and every game that shows the block, now or
 * later, gets it. Kept as vanilla's own entity data values (what vanilla's entity data packet carries), so a change
 * is exactly what the entity would have after the same modify_entity{ }.
 *
 * <p>Saved in the chunk (its Bukkit data container, key lullaby:block_parts) when a change is made, read back when
 * the chunk loads and forgotten when it unloads. A change belongs to the block it was made on: it is dropped when a
 * player breaks the block or places one there, and ignored when another block stands there (broken some other way).
 * The saved bytes are vanilla's entity data format of this Minecraft version; after an update they are dropped
 * (written with the data version, a red line in the log says so).
 *
 * <p>Threads: changes on the main thread; the players' hooks read them on Netty's threads (concurrent maps,
 * each chunk's map replaced whole).
 */
public final class BlockParts {

    /** A block's changed parts: the block they were made on, and per part name its entity data (non-default values). */
    record Changed(Block block, Map<String, List<SynchedEntityData.DataValue<?>>> data) {
    }

    /** world → chunk → block position → its changes. Each chunk's map is never changed, only replaced. */
    private static final Map<ResourceKey<Level>, ConcurrentHashMap<Long, Map<Long, Changed>>> CHANGED = new ConcurrentHashMap<>();
    private static final Listener LISTENER = new Listener() { };
    private static NamespacedKey key;

    private BlockParts() {
    }

    /** Listens for chunks and block changes; reads the chunks already loaded. Plugin start, main thread. */
    static void start(Plugin plugin) {
        key = new NamespacedKey("lullaby", "block_parts");
        var pm = Bukkit.getPluginManager();
        pm.registerEvent(ChunkLoadEvent.class, LISTENER, EventPriority.LOWEST, (l, e) -> {
            if (e instanceof ChunkLoadEvent c) read(c.getChunk());
        }, plugin);
        pm.registerEvent(ChunkUnloadEvent.class, LISTENER, EventPriority.MONITOR, (l, e) -> {
            if (e instanceof ChunkUnloadEvent c) forget(c.getChunk());
        }, plugin);
        pm.registerEvent(BlockBreakEvent.class, LISTENER, EventPriority.MONITOR, (l, e) -> {
            if (e instanceof BlockBreakEvent b) clear(b.getBlock());
        }, plugin, true);
        pm.registerEvent(BlockPlaceEvent.class, LISTENER, EventPriority.MONITOR, (l, e) -> {
            if (e instanceof BlockPlaceEvent b) clear(b.getBlock());
        }, plugin, true);
        for (org.bukkit.World w : Bukkit.getWorlds()) for (org.bukkit.Chunk c : w.getLoadedChunks()) read(c);
    }

    /** The changed entity data of one part, or null (none, or made on another block). Any thread. */
    static List<SynchedEntityData.DataValue<?>> changed(ResourceKey<Level> world, BlockPos pos, Block block, String name) {
        if (name == null) return null;
        ConcurrentHashMap<Long, Map<Long, Changed>> chunks = CHANGED.get(world);
        if (chunks == null) return null;
        Map<Long, Changed> at = chunks.get(chunkKey(pos.getX() >> 4, pos.getZ() >> 4));
        Changed c = at == null ? null : at.get(pos.asLong());
        return c == null || c.block != block ? null : c.data.get(name);
    }

    /**
     * modify_entity{ } on a block_part: changes one named part of the block at x, y, z with entity fields (as modify_entity{ }),
     * or puts it back as register_block{ } gave it (reset = true). False: chunk not loaded, or the block there has no
     * part of that name. Main thread.
     */
    public static boolean modify(Object worldKey, int x, int y, int z, String name, Object wire, IntFunction<Object> slots) {
        Fields a = new Fields("modify_entity{}", wire);
        boolean reset = a.bool("reset", false);
        @SuppressWarnings("unchecked")
        ServerLevel level = MinecraftServer.getServer().getLevel((ResourceKey<Level>) worldKey);
        BlockPos pos = new BlockPos(x, y, z);
        BlockState state = level == null ? null : level.getBlockStateIfLoaded(pos);
        CustomBlocks.Placed part = state == null ? null : CustomBlocks.part(state, name);
        if (part == null) {
            // nothing to check the fields against: which fields an entity takes depends on its type
            return false;
        }
        Entity body = Entities.create(part.type(), new Entities.Place(level, 0, 0, 0, 0, 0), "modify_entity{}");
        List<SynchedEntityData.DataValue<?>> now = changed(level.dimension(), pos, state.getBlock(), name);
        if (!reset) {
            body.getEntityData().assignValues(now != null ? now : part.data());
            for (Runnable change : Entities.prepare(a, body, slots, true, true)) change.run();
        } else {
            body.getEntityData().assignValues(part.data());
        }
        a.done();
        List<SynchedEntityData.DataValue<?>> data = body.getEntityData().getNonDefaultValues();
        put(level, pos, state.getBlock(), name, reset ? null : (data == null ? List.of() : List.copyOf(data)));
        CustomBlocks.showPartChange(level, pos, name, body.getEntityData().packAll());
        return true;
    }

    /** The names of the block's named parts there; null if its chunk isn't loaded. Main thread. */
    public static List<String> names(Object worldKey, int x, int y, int z) {
        @SuppressWarnings("unchecked")
        ServerLevel level = MinecraftServer.getServer().getLevel((ResourceKey<Level>) worldKey);
        BlockState state = level == null ? null : level.getBlockStateIfLoaded(new BlockPos(x, y, z));
        return state == null ? null : CustomBlocks.partNames(state);
    }

    // ---- keeping and saving ----

    private static void put(ServerLevel level, BlockPos pos, Block block, String name, List<SynchedEntityData.DataValue<?>> data) {
        long ck = chunkKey(pos.getX() >> 4, pos.getZ() >> 4);
        ConcurrentHashMap<Long, Map<Long, Changed>> chunks = CHANGED.computeIfAbsent(level.dimension(), k -> new ConcurrentHashMap<>());
        Map<Long, Changed> at = new HashMap<>(chunks.getOrDefault(ck, Map.of()));
        Changed old = at.get(pos.asLong());
        Map<String, List<SynchedEntityData.DataValue<?>>> byName = new HashMap<>(old != null && old.block == block ? old.data : Map.of());
        if (data == null) byName.remove(name);
        else byName.put(name, data);
        if (byName.isEmpty()) at.remove(pos.asLong());
        else at.put(pos.asLong(), new Changed(block, Map.copyOf(byName)));
        setChunk(level, ck, at);
    }

    /**
     * modify_block{ }: puts the state at x, y, z the way vanilla's /setblock does (SetBlockCommand). physics false:
     * as "/setblock ... strict" (players get it, nothing else reacts: no neighbor or shape updates, no onPlace).
     * physics true: as plain /setblock: the state is first fitted to its neighbors (stairs connect), then the
     * properties the script named ({@code named}: names one per line, "*": all) are put back as given, and the
     * neighbors get vanilla's updates. Another block there (not only other properties) drops the old block's part
     * changes. False: the chunk isn't loaded (nothing loads it). Main thread.
     */
    public static boolean setBlock(Object worldKey, int x, int y, int z, int stateId, boolean physics, String named) {
        @SuppressWarnings("unchecked")
        ServerLevel level = MinecraftServer.getServer().getLevel((ResourceKey<Level>) worldKey);
        BlockPos pos = new BlockPos(x, y, z);
        BlockState old = level == null ? null : level.getBlockStateIfLoaded(pos);
        if (old == null) return false;
        BlockState state = Block.stateById(stateId);
        if (!physics) {
            if (old.getBlock() != state.getBlock()) clear(level, x, y, z);
            level.setBlock(pos, state, Block.UPDATE_CLIENTS | Block.UPDATE_SKIP_ALL_SIDEEFFECTS);
            return true;
        }
        BlockState shaped = state;
        if (!named.equals("*")) {
            shaped = Block.updateFromNeighbourShapes(state, level, pos);
            if (shaped.isAir()) shaped = state; // as vanilla's BlockInput.place
            for (String name : named.isEmpty() ? new String[0] : named.split("\n")) {
                Property<?> p = state.getBlock().getStateDefinition().getProperty(name);
                if (p != null && shaped.hasProperty(p)) shaped = copy(shaped, p, state);
            }
        }
        if (old.getBlock() != shaped.getBlock()) clear(level, x, y, z);
        level.setBlock(pos, shaped, Block.UPDATE_CLIENTS | Block.UPDATE_SKIP_BLOCK_ENTITY_SIDEEFFECTS);
        level.updateNeighboursOnBlockSet(pos, old);
        return true;
    }

    private static <T extends Comparable<T>> BlockState copy(BlockState into, Property<T> p, BlockState from) {
        return into.setValue(p, from.getValue(p));
    }

    private static void clear(org.bukkit.block.Block b) {
        clear(((org.bukkit.craftbukkit.CraftWorld) b.getWorld()).getHandle(), b.getX(), b.getY(), b.getZ());
    }

    private static void clear(ServerLevel level, int x, int y, int z) {
        ConcurrentHashMap<Long, Map<Long, Changed>> chunks = CHANGED.get(level.dimension());
        long ck = chunkKey(x >> 4, z >> 4);
        Map<Long, Changed> at = chunks == null ? null : chunks.get(ck);
        long pos = BlockPos.asLong(x, y, z);
        if (at == null || !at.containsKey(pos)) return;
        Map<Long, Changed> rest = new HashMap<>(at);
        rest.remove(pos);
        setChunk(level, ck, rest);
    }

    /** Replaces a chunk's changes here and in its saved data (the chunk is loaded: its block was just read). */
    private static void setChunk(ServerLevel level, long ck, Map<Long, Changed> at) {
        ConcurrentHashMap<Long, Map<Long, Changed>> chunks = CHANGED.computeIfAbsent(level.dimension(), k -> new ConcurrentHashMap<>());
        org.bukkit.Chunk chunk = level.getWorld().getChunkAt((int) (ck >> 32), (int) ck);
        if (at.isEmpty()) {
            chunks.remove(ck);
            chunk.getPersistentDataContainer().remove(key);
        } else {
            chunks.put(ck, Map.copyOf(at));
            chunk.getPersistentDataContainer().set(key, PersistentDataType.BYTE_ARRAY, encode(at));
        }
    }

    private static void read(org.bukkit.Chunk chunk) {
        byte[] bytes = chunk.getPersistentDataContainer().get(key, PersistentDataType.BYTE_ARRAY);
        if (bytes == null) return;
        ServerLevel level = ((org.bukkit.craftbukkit.CraftWorld) chunk.getWorld()).getHandle();
        Map<Long, Changed> at = decode(bytes);
        if (at == null) {
            // FORMAT: saved block part changes from another Minecraft version
            Bukkit.getLogger().severe("[lullaby] changed block parts (modify_entity{ } on block_part) in chunk " + chunk.getX() + " " + chunk.getZ()
                    + " of " + chunk.getWorld().getName() + " were saved by another Minecraft version and are dropped");
            chunk.getPersistentDataContainer().remove(key);
            return;
        }
        CHANGED.computeIfAbsent(level.dimension(), k -> new ConcurrentHashMap<>()).put(chunkKey(chunk.getX(), chunk.getZ()), Map.copyOf(at));
    }

    private static void forget(org.bukkit.Chunk chunk) {
        ServerLevel level = ((org.bukkit.craftbukkit.CraftWorld) chunk.getWorld()).getHandle();
        ConcurrentHashMap<Long, Map<Long, Changed>> chunks = CHANGED.get(level.dimension());
        if (chunks != null) chunks.remove(chunkKey(chunk.getX(), chunk.getZ()));
    }

    // FORMAT: lullaby:block_parts in a chunk: data version, count, then per block: position (long), block id, count,
    // per part: name, count, vanilla's entity data values (id byte, then DataValue.write).
    private static byte[] encode(Map<Long, Changed> at) {
        RegistryFriendlyByteBuf buf = new RegistryFriendlyByteBuf(Unpooled.buffer(), MinecraftServer.getServer().registryAccess());
        buf.writeVarInt(SharedConstants.getCurrentVersion().dataVersion().version());
        buf.writeVarInt(at.size());
        for (Map.Entry<Long, Changed> e : at.entrySet()) {
            buf.writeLong(e.getKey());
            buf.writeUtf(BuiltInRegistries.BLOCK.getKey(e.getValue().block).toString());
            buf.writeVarInt(e.getValue().data.size());
            for (Map.Entry<String, List<SynchedEntityData.DataValue<?>>> p : e.getValue().data.entrySet()) {
                buf.writeUtf(p.getKey());
                buf.writeVarInt(p.getValue().size());
                for (SynchedEntityData.DataValue<?> v : p.getValue()) v.write(buf);
            }
        }
        byte[] out = new byte[buf.readableBytes()];
        buf.readBytes(out);
        return out;
    }

    /** null: written by another Minecraft version (or broken). */
    private static Map<Long, Changed> decode(byte[] bytes) {
        try {
            RegistryFriendlyByteBuf buf = new RegistryFriendlyByteBuf(Unpooled.wrappedBuffer(bytes), MinecraftServer.getServer().registryAccess());
            if (buf.readVarInt() != SharedConstants.getCurrentVersion().dataVersion().version()) return null;
            Map<Long, Changed> at = new HashMap<>();
            for (int n = buf.readVarInt(); n > 0; n--) {
                long pos = buf.readLong();
                Block block = BuiltInRegistries.BLOCK.getValue(Identifier.parse(buf.readUtf()));
                Map<String, List<SynchedEntityData.DataValue<?>>> byName = new HashMap<>();
                for (int p = buf.readVarInt(); p > 0; p--) {
                    String name = buf.readUtf();
                    List<SynchedEntityData.DataValue<?>> values = new ArrayList<>();
                    for (int v = buf.readVarInt(); v > 0; v--) values.add(SynchedEntityData.DataValue.read(buf, buf.readUnsignedByte()));
                    byName.put(name, List.copyOf(values));
                }
                at.put(pos, new Changed(block, Map.copyOf(byName)));
            }
            return at;
        } catch (RuntimeException broken) {
            return null;
        }
    }

    private static long chunkKey(int x, int z) {
        return ((long) x << 32) | (z & 0xFFFFFFFFL);
    }
}
