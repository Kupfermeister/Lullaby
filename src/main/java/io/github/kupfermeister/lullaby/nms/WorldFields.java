package io.github.kupfermeister.lullaby.nms;

import io.github.kupfermeister.lullaby.lua.Wire;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.StringJoiner;
import java.util.function.IntFunction;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Property;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.gamerules.GameRule;
import net.minecraft.world.level.levelgen.WorldgenRandom;
import net.minecraft.world.level.storage.LevelData;
import org.bukkit.Location;

/**
 * The small fields of worlds, chunks, blocks, block states and the server (jft 2026-11-29), and the actions that change
 * some of them: modify_world{ } and modify_chunk{ }. Each enum here owns its object's field list, as Entities.Field
 * does for entities: the library reads the names once at startup and asks for a field by its number. A field's text
 * is in the object's doc block (blocks.lua, data.lua); the docs build checks both name the same fields (fields-from).
 * Every read gives a value ToLua.java knows (a Wire.Tree for tables and lists); nil (null) where there is nothing
 * (an unloaded world or chunk). Main thread only.
 */
public final class WorldFields {

    private WorldFields() {
    }

    private static MinecraftServer server() {
        return MinecraftServer.getServer();
    }

    /** A block in a value tree (chunk.block_entities): its world id and position; the library makes the block object. */
    public record BlockAt(String world, int x, int y, int z) {
    }

    /** "name=0 name=1 ..." of an enum's constants, lowercase (for the library, once at startup). */
    public static String names(Enum<?>[] values) {
        StringJoiner out = new StringJoiner(" ");
        for (Enum<?> v : values) out.add(v.name().toLowerCase(Locale.ROOT) + "=" + v.ordinal());
        return out.toString();
    }

    // ---- worlds ----

    /** The world fields Java reads (world( ) in blocks.lua; id, name, loaded, marks, template and data are the library's). */
    public enum WorldField { SEED, MIN_Y, MAX_Y, SEA_LEVEL, WEATHER, DIFFICULTY, SPAWN, GAMERULES, PLAYERS, ENTITIES }

    public static String worldFields() {
        return names(WorldField.values());
    }

    /** A world field; null if the world isn't loaded. */
    public static Object world(ResourceKey<Level> world, int number) {
        ServerLevel level = server().getLevel(world);
        if (level == null) return null;
        return switch (WorldField.values()[number]) {
            case SEED -> (double) level.getSeed();
            case MIN_Y -> level.getMinY();
            case MAX_Y -> level.getMaxY();
            case SEA_LEVEL -> level.getSeaLevel();
            case WEATHER -> level.isThundering() ? "thunder" : level.isRaining() ? "rain" : "clear";
            case DIFFICULTY -> level.getWorld().getDifficulty().name().toLowerCase(Locale.ROOT); // Paper keeps one per world
            case SPAWN -> {
                LevelData.RespawnData r = level.getRespawnData();
                ServerLevel in = server().getLevel(r.dimension());
                BlockPos p = r.pos();
                yield in == null ? null : new Location(in.getWorld(), p.getX() + 0.5, p.getY(), p.getZ() + 0.5, r.yaw(), r.pitch());
            }
            case GAMERULES -> {
                Map<Object, Object> out = new LinkedHashMap<>();
                for (GameRule<?> rule : BuiltInRegistries.GAME_RULE) {
                    if (!rule.isEnabled(level.enabledFeatures())) continue; // a rule of a feature this world doesn't have
                    Object v = level.getGameRules().get(rule);
                    out.put(Worlds.shortId(rule.getIdentifier().toString()), v instanceof Integer i ? (Object) (double) i : v);
                }
                yield new Wire.Tree(out);
            }
            case PLAYERS -> new Wire.Tree(new ArrayList<Object>(level.players()));
            case ENTITIES -> {
                List<Object> out = new ArrayList<>();
                for (Entity e : level.getAllEntities()) if (!e.isRemoved()) out.add(e);
                yield new Wire.Tree(out);
            }
        };
    }

    /**
     * modify_world{ world = w, difficulty = , spawn = , gamerules = { } }: all checked first, then changed. false if
     * the world isn't loaded.
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    public static boolean modifyWorld(Object wire, IntFunction<Object> slots) {
        Fields a = new Fields("modify_world{}", wire);
        ResourceKey<Level> world = (ResourceKey<Level>) slots.apply(((Number) a.raw("world")).intValue());
        List<Runnable> changes = new ArrayList<>();
        ServerLevel level = server().getLevel(world);
        if (a.has("difficulty")) {
            Map<String, org.bukkit.Difficulty> names = new LinkedHashMap<>();
            for (org.bukkit.Difficulty d : org.bukkit.Difficulty.values()) names.put(d.name().toLowerCase(Locale.ROOT), d);
            org.bukkit.Difficulty d = a.choice("difficulty", names, null);
            changes.add(() -> level.getWorld().setDifficulty(d));
        }
        if (a.has("spawn")) {
            Entities.Place at = Entities.place(rename(a, "spawn"), "modify_world{}", slots);
            changes.add(() -> level.setRespawnData(LevelData.RespawnData.of(at.level().dimension(),
                    BlockPos.containing(at.x(), at.y(), at.z()), at.yaw(), at.pitch())));
        }
        if (a.has("gamerules")) {
            Map<GameRule<?>, Object> rules = WorldRules.gamerules(a);
            changes.add(() -> {
                for (Map.Entry<GameRule<?>, Object> e : rules.entrySet()) level.getGameRules().set((GameRule) e.getKey(), e.getValue(), level);
            });
        }
        a.done();
        // FORMAT: modify_world{} with nothing to change
        if (changes.isEmpty()) throw new IllegalArgumentException("modify_world{}: nothing to change (give difficulty, spawn or gamerules)");
        if (level == null) return false;
        for (Runnable c : changes) c.run();
        return true;
    }

    /** Entities.place reads "location": the same reader for another field name. */
    private static Fields rename(Fields a, String field) {
        Wire.Table t = new Wire.Table();
        t.hash.put("location", a.raw(field));
        return new Fields(a.what() + " " + field, t);
    }

    // ---- chunks ----

    public enum ChunkField { PLAYERS, BLOCK_ENTITIES, FORCE_LOADED, INHABITED_TIME, SLIME_CHUNK, GENERATED }

    public static String chunkFields() {
        return names(ChunkField.values());
    }

    /** A chunk field; null if the chunk isn't loaded (slime_chunk, force_loaded and generated work for unloaded chunks too). */
    public static Object chunk(ResourceKey<Level> world, int x, int z, int number) {
        ServerLevel level = server().getLevel(world);
        if (level == null) return null;
        ChunkField field = ChunkField.values()[number];
        if (field == ChunkField.SLIME_CHUNK) {
            // vanilla's slime chunk rule (SlimeSpawnRules): the world seed, the chunk, and its fixed salt
            return WorldgenRandom.seedSlimeChunk(x, z, level.getSeed(), 987234911L).nextInt(10) == 0;
        }
        if (field == ChunkField.FORCE_LOADED) return level.getForceLoadedChunks().contains(ChunkPos.pack(x, z));
        // Paper's own check: a loaded chunk at once; else its saved status (read from the disk now, never generates)
        if (field == ChunkField.GENERATED) return level.getWorld().isChunkGenerated(x, z);
        LevelChunk chunk = level.getChunkSource().getChunkNow(x, z);
        if (chunk == null) return null;
        return switch (field) {
            case PLAYERS -> {
                List<Object> out = new ArrayList<>();
                for (var p : level.players()) if (p.chunkPosition().x() == x && p.chunkPosition().z() == z) out.add(p);
                yield new Wire.Tree(out);
            }
            case BLOCK_ENTITIES -> {
                List<Object> out = new ArrayList<>();
                String id = world.identifier().toString();
                for (BlockPos p : chunk.getBlockEntities().keySet()) out.add(new BlockAt(id, p.getX(), p.getY(), p.getZ()));
                yield new Wire.Tree(out);
            }
            case INHABITED_TIME -> (double) chunk.getInhabitedTime();
            default -> throw new IllegalStateException("Lullaby bug: chunk field " + field);
        };
    }

    /** modify_chunk{ chunk = c, force_loaded = } (the library sends the chunk as world slot, x, z). false: world not loaded. */
    @SuppressWarnings("unchecked")
    /**
     * modify_chunk{ }: force_loaded (vanilla's /forceload: loaded and ticking, saved) and loaded (Lullaby's load-only
     * hold, ChunkLoads.java: never ticks, never generates). Boolean.TRUE/FALSE when done, or a ChunkLoads job number
     * while loaded = true still loads the chunk (Lua waits for it).
     */
    public static Object modifyChunk(Object wire, IntFunction<Object> slots) {
        Fields a = new Fields("modify_chunk{}", wire);
        List<Object> c = a.list("chunk");
        ResourceKey<Level> world = (ResourceKey<Level>) slots.apply(((Number) c.get(0)).intValue());
        int x = ((Number) c.get(1)).intValue(), z = ((Number) c.get(2)).intValue();
        // FORMAT: modify_chunk{} without anything to change
        if (!a.has("force_loaded") && !a.has("loaded")) a.required("loaded", "true or false (or force_loaded = true or false)");
        Boolean forced = a.has("force_loaded") ? a.bool("force_loaded", false) : null;
        Boolean loaded = a.has("loaded") ? a.bool("loaded", false) : null;
        a.done();
        ServerLevel level = server().getLevel(world);
        if (level == null) return Boolean.FALSE;
        if (forced != null) level.setChunkForced(x, z, forced); // as /forceload: loads it now (true) and keeps it loaded
        if (loaded == null) return Boolean.TRUE;
        if (!loaded) {
            ChunkLoads.release(level, x, z);
            return Boolean.TRUE;
        }
        return ChunkLoads.hold(level, x, z);
    }

    /** A modify_chunk{ loaded = true } job's answer: null while it loads. */
    public static Boolean chunkJob(int id) {
        return ChunkLoads.job(id);
    }

    // ---- blocks ----

    public enum BlockField { LIGHT, SKY_LIGHT, BLOCK_LIGHT, BIOME, REDSTONE_POWER, CHUNK }

    public static String blockFields() {
        return names(BlockField.values());
    }

    /** A block field; null if its chunk isn't loaded (never loads one). */
    public static Object block(ResourceKey<Level> world, int x, int y, int z, int number) {
        ServerLevel level = server().getLevel(world);
        if (level == null || level.getChunkSource().getChunkNow(x >> 4, z >> 4) == null) return null;
        BlockPos p = new BlockPos(x, y, z);
        return switch (BlockField.values()[number]) {
            case LIGHT -> level.getMaxLocalRawBrightness(p); // what mobs and crops see: sky light (with the time of day) or block light
            case SKY_LIGHT -> level.getBrightness(LightLayer.SKY, p);
            case BLOCK_LIGHT -> level.getBrightness(LightLayer.BLOCK, p);
            case BIOME -> level.getBiome(p).unwrapKey().map(k -> k.identifier().toString()).orElse(null);
            case REDSTONE_POWER -> level.getBestNeighborSignal(p);
            case CHUNK -> level.getWorld().getChunkAt(x >> 4, z >> 4);
        };
    }

    // ---- block states (more than BlockFields' fields: those are register_block{ }'s) ----

    public enum StateField { PROPERTIES, ALL_STATES, DEFAULT, ITEM }

    public static String stateFields() {
        return names(StateField.values());
    }

    /** A block state field; states go as vanilla's state numbers in a value tree. */
    public static Object state(int stateId, int number) {
        BlockState s = Block.stateById(stateId);
        return switch (StateField.values()[number]) {
            case PROPERTIES -> {
                Map<Object, Object> out = new LinkedHashMap<>();
                for (Property<?> p : s.getProperties()) out.put(p.getName(), propertyValue(s, p));
                yield new Wire.Tree(out);
            }
            case ALL_STATES -> {
                List<Object> out = new ArrayList<>();
                for (BlockState each : s.getBlock().getStateDefinition().getPossibleStates()) out.add(each);
                yield new Wire.Tree(out);
            }
            case DEFAULT -> org.bukkit.craftbukkit.block.data.CraftBlockData.createData(s.getBlock().defaultBlockState());
            case ITEM -> {
                var item = s.getBlock().asItem();
                yield item == net.minecraft.world.item.Items.AIR ? null : BuiltInRegistries.ITEM.getKey(item).toString();
            }
        };
    }

    /** A property's value as block_state reads it: booleans and numbers as they are, everything else by its name. */
    private static <T extends Comparable<T>> Object propertyValue(BlockState s, Property<T> p) {
        T v = s.getValue(p);
        if (v instanceof Boolean b) return b;
        if (v instanceof Integer i) return (double) i;
        return p.getName(v);
    }

    // ---- the server ----

    public enum ServerField { TPS, MSPT, MAX_PLAYERS, MOTD, MINECRAFT_VERSION, TICKS }

    public static String serverFields() {
        return names(ServerField.values());
    }

    public static Object server(int number) {
        MinecraftServer s = server();
        return switch (ServerField.values()[number]) {
            case MSPT -> s.getAverageTickTimeNanos() / 1_000_000.0;
            case TPS -> {
                // vanilla's target rate (20, or what /tick rate set), lower when ticks take longer than they may
                double rate = s.tickRateManager().tickrate();
                double mspt = s.getAverageTickTimeNanos() / 1_000_000.0;
                yield mspt <= 0 ? rate : Math.min(rate, 1000.0 / mspt);
            }
            case MAX_PLAYERS -> s.getPlayerList().getMaxPlayers();
            case MOTD -> s.getMotd();
            case MINECRAFT_VERSION -> SharedConstants.getCurrentVersion().name();
            case TICKS -> s.getTickCount();
        };
    }
}
