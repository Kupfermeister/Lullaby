package io.github.kupfermeister.lullaby.nms;

import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.ChunkPos;
import org.bukkit.Bukkit;
import org.bukkit.NamespacedKey;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.world.ChunkLoadEvent;
import org.bukkit.event.world.EntitiesLoadEvent;
import org.bukkit.event.world.WorldLoadEvent;
import org.bukkit.event.world.WorldUnloadEvent;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.Plugin;

/**
 * register_world{ entities = { } }: placed entities. Each one is made once per "cycle" of its world at its spot, as a
 * normal summon{ } (Lua makes it from its blueprint and runs its spawned function), and is then a completely normal
 * saved entity: it survives chunk unloads, can wander, be changed, die (dead stays dead until the next cycle).
 *
 * <p><b>Cycles.</b> A world's cycle starts at every load of the scripts (start, /lullaby reload) and whenever the world
 * itself loads. Each cycle gets a random token. A placed entity carries "world TAB name TAB token" in its plugin data
 * ({@link #KEY}); whenever one is seen whose token isn't its world's current one (the scan at a new load, or its
 * chunk's entities loading), it is removed. So a copy saved in a far chunk in an earlier cycle is removed the moment
 * that chunk loads again, without loading or scanning anything else.
 *
 * <p><b>Making them.</b> A spot is made when its chunk is fully loaded with its entities (never loads a chunk): checked
 * at the tick after a new load, after its world loads, after its chunk's entities load and after the chunk itself loads
 * (either can come last). Not earlier: Paper saves the entities of a chunk that never fully loaded without firing
 * EntitiesUnloadEvent, so Lullaby couldn't put entity.data in first (while the server starts, chunks near a world's
 * spawn often load only that far and unload again). "Made this cycle" is set before the
 * spawn, so a refused spawn or an error is not tried again until the next cycle.
 *
 * <p>Listeners exist only while some register_world{ } has entities. Lives as long as the plugin (WorldRules). Main
 * thread.
 */
public final class PlacedEntities {

    /** Lua makes one: the world id and the spot's name (worlds.lua I.placed_spawn). */
    public interface Spawner {
        void spawn(String world, String name);
    }

    /** One spot of a register_world{ }: its name (the key in entities) and where it is made. */
    record Spot(String name, double x, double y, double z) {
        int chunkX() {
            return (int) Math.floor(x) >> 4;
        }

        int chunkZ() {
            return (int) Math.floor(z) >> 4;
        }
    }

    static final NamespacedKey KEY = new NamespacedKey("lullaby", "placed");

    private final WorldRules rules;
    private final Plugin plugin;
    private final Map<String, String> tokens = new HashMap<>(); // world id -> its cycle's token
    private final Set<String> made = new HashSet<>(); // "world TAB name": made this cycle (alive or not)
    private final Set<String> due = new LinkedHashSet<>(); // worlds to check at the next tick
    private final Listener listener = new Listener() {
    };
    private boolean listening, used;

    PlacedEntities(WorldRules rules, Plugin plugin) {
        this.rules = rules;
        this.plugin = plugin;
    }

    private static MinecraftServer server() {
        return MinecraftServer.getServer();
    }

    /**
     * A new load of the scripts: every world starts a new cycle. Placed entities of the old cycles in loaded chunks are
     * removed now; those in unloaded chunks when their chunk loads. {@code any}: whether some registration has entities.
     */
    void restart(boolean any) {
        tokens.clear();
        made.clear();
        due.clear();
        if (any || used) { // scan only if this load or the one before used placed entities (unused costs nothing)
            for (ServerLevel level : server().getAllLevels()) {
                for (Entity e : level.getAllEntities()) cull(e.getBukkitEntity());
                due.add(level.dimension().identifier().toString());
            }
        }
        used = any;
        if (any && !listening) listen();
        if (!any && listening) {
            HandlerList.unregisterAll(listener);
            listening = false;
        }
    }

    private void listen() {
        listening = true;
        var pm = Bukkit.getPluginManager();
        pm.registerEvent(EntitiesLoadEvent.class, listener, EventPriority.LOWEST, (x, e) -> {
            if (!(e instanceof EntitiesLoadEvent load)) return;
            for (org.bukkit.entity.Entity entity : load.getEntities()) cull(entity);
            String world = Nms.worldIdOf(load.getWorld());
            if (hasSpotIn(world, load.getChunk().getX(), load.getChunk().getZ())) due.add(world);
        }, plugin);
        pm.registerEvent(ChunkLoadEvent.class, listener, EventPriority.MONITOR, (x, e) -> {
            if (!(e instanceof ChunkLoadEvent load)) return;
            String world = Nms.worldIdOf(load.getWorld());
            if (hasSpotIn(world, load.getChunk().getX(), load.getChunk().getZ())) due.add(world);
        }, plugin);
        pm.registerEvent(WorldLoadEvent.class, listener, EventPriority.MONITOR, (x, e) -> {
            if (e instanceof WorldLoadEvent load) due.add(Nms.worldIdOf(load.getWorld()));
        }, plugin);
        pm.registerEvent(WorldUnloadEvent.class, listener, EventPriority.MONITOR, (x, e) -> {
            if (!(e instanceof WorldUnloadEvent unload) || unload.isCancelled()) return;
            String world = Nms.worldIdOf(unload.getWorld());
            tokens.remove(world); // its next load is a new cycle
            made.removeIf(k -> k.startsWith(world + "\t"));
            due.remove(world);
        }, plugin);
    }

    /** Removes a placed entity of an old cycle (any other entity: nothing). */
    private void cull(org.bukkit.entity.Entity e) {
        String tag = e.getPersistentDataContainer().get(KEY, PersistentDataType.STRING);
        if (tag == null) return;
        String[] parts = tag.split("\t", 3);
        if (parts.length == 3 && parts[2].equals(tokens.get(parts[0]))) return; // this cycle's
        e.remove();
    }

    private boolean hasSpotIn(String world, int chunkX, int chunkZ) {
        WorldRules.Rule r = rules.rule(world);
        if (r == null) return false;
        for (Spot s : r.entities()) if (s.chunkX() == chunkX && s.chunkZ() == chunkZ) return true;
        return false;
    }

    /** Each tick (while scripts are loaded): makes the spots of due worlds whose chunk has its entities loaded. */
    public void tick(Spawner spawner) {
        if (due.isEmpty()) return;
        String[] worlds = due.toArray(new String[0]);
        due.clear();
        for (String world : worlds) {
            WorldRules.Rule r = rules.rule(world);
            ServerLevel level = r == null || r.entities().isEmpty() ? null : Nms.level(world);
            if (level == null) continue;
            for (Spot s : r.entities()) {
                String key = world + "\t" + s.name();
                if (made.contains(key) || level.getChunkSource().getChunkNow(s.chunkX(), s.chunkZ()) == null
                        || !level.areEntitiesLoaded(ChunkPos.pack(s.chunkX(), s.chunkZ()))) continue;
                made.add(key);
                spawner.spawn(world, s.name());
            }
        }
    }

    /** Lua made a spot's entity: it gets the mark of its world's cycle (worlds.lua, right after summon{ }). */
    public void mark(Object slotValue, String world, String name) {
        Entity e = Entities.entity(slotValue);
        if (e == null) return; // a spawn handler removed it already
        String token = tokens.computeIfAbsent(world, w -> UUID.randomUUID().toString());
        e.getBukkitEntity().getPersistentDataContainer().set(KEY, PersistentDataType.STRING, world + "\t" + name + "\t" + token);
    }

    /** The names a registration's entities are read from (for WorldRules.one). */
    static List<Spot> spots(Fields a) {
        if (!a.has("entities")) return List.of();
        java.util.ArrayList<Spot> out = new java.util.ArrayList<>();
        for (Object o : a.list("entities")) {
            List<Object> l = a.list(o, "entities");
            out.add(new Spot(String.valueOf(l.get(0)), a.number(l.get(1), "entities"), a.number(l.get(2), "entities"),
                    a.number(l.get(3), "entities")));
        }
        return List.copyOf(out);
    }
}
