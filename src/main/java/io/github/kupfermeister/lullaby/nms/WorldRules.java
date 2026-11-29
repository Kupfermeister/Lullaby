package io.github.kupfermeister.lullaby.nms;

import io.github.kupfermeister.lullaby.debug.SilentErrors;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import io.github.kupfermeister.lullaby.lua.Wire;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.RegistryOps;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.dedicated.DedicatedServerProperties;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Util;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.dimension.BuiltinDimensionTypes;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.dimension.LevelStem;
import net.minecraft.world.level.gamerules.GameRule;
import net.minecraft.world.level.levelgen.WorldDimensions;
import net.minecraft.world.level.levelgen.WorldGenSettings;
import net.minecraft.world.level.levelgen.WorldOptions;
import net.minecraft.world.level.storage.LevelStorageSource;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.WorldCreator;
import org.bukkit.craftbukkit.CraftWorld;
import org.bukkit.craftbukkit.entity.CraftPlayer;
import org.bukkit.entity.Player;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.event.world.WorldLoadEvent;
import org.bukkit.plugin.Plugin;

/**
 * register_world{ }: worlds the scripts declare, with their generator, dimension, gamerules, game mode, inventory group,
 * forced spawn and the spots of their placed entities (PlacedEntities; the script side is worlds.lua; marks, blocks,
 * the entities' blueprints and the entering/leaving/spawned functions stay in Lua).
 * Copies made by copy_world{ } name their template in {@code lullaby_template.txt} in their folder and follow the
 * template's registration. One WorldRules per plugin run (Engine), so its listeners outlast reloads; each load gives
 * it the new registrations whole ({@link #declare}).
 *
 * <p><b>Generator and dimension.</b> A world keeps its generator in vanilla's world_gen_settings.dat (in its folder's
 * data), which Paper reads when it loads the world. A registration writes that file when a generator field is given
 * (or the world is new): the stem (dimension type + chunk generator) goes under all three vanilla stem keys, so Paper
 * finds it whatever environment it loads with. New terrain then generates with it; chunks already made stay. A world
 * that is loaded keeps its generator until it loads again (Paper builds the generator once); the main world's comes
 * from server.properties and can't be set here.
 *
 * <p><b>Players.</b> Whenever a player gets into a world (teleport, portal, respawn, join) the order is: the old world's
 * leaving function, the inventory group swap (PlayerGroups), the world's game mode, the forced spawn, the entering
 * function. Unregistered worlds belong to group "default" and keep vanilla's game mode. Main thread.
 */
public final class WorldRules {

    /** What Lua runs: "entering" or "leaving", the player, the world, the world they came from (null), the cause. */
    public interface Calls {
        void call(String kind, UUID player, String world, String from, String cause);
    }

    /** One registration. {@code spawn}: x, y, z, yaw, pitch, or null (forced_spawn = false). */
    record Rule(String id, GameType gameMode, String group, double[] spawn, Map<GameRule<?>, Object> gamerules,
                boolean hasEntering, boolean hasLeaving, List<PlacedEntities.Spot> entities) {
    }

    private static final String TEMPLATE_FILE = "lullaby_template.txt";
    /** The generators, in the order docs and errors list them; "dimension" takes the dimension's own. */
    private static final List<String> GENERATORS = List.of("void", "flat", "normal", "large_biomes", "amplified", "dimension");
    private static final Map<String, GameType> GAME_MODES = new LinkedHashMap<>();
    static {
        for (GameType t : GameType.values()) GAME_MODES.put(t.getName(), t);
    }

    /** The plugin's one WorldRules (Engine makes it), for teleport{ world = } in Entities. */
    static WorldRules instance;

    private final PlacedEntities placed;

    public WorldRules(Plugin plugin) {
        instance = this;
        placed = new PlacedEntities(this, plugin);
    }

    /** register_world{ entities = { } }: the placed entities of every registered world. */
    public PlacedEntities placed() {
        return placed;
    }

    private Map<String, Rule> rules = Map.of();
    private final Map<String, String> templates = new HashMap<>(); // world id -> template id ("" none); cache
    private final Map<UUID, String> causes = new HashMap<>(); // a teleport into another world: its cause, until it lands
    private final Map<UUID, String> respawnFrom = new HashMap<>(); // between PlayerRespawnEvent and the respawn's end
    private Calls calls = (kind, player, world, from, cause) -> { };

    private static MinecraftServer server() {
        return MinecraftServer.getServer();
    }

    // ---- the registrations ----

    /** The rule a world follows: its own, or its template's; null if none. */
    Rule rule(String worldId) {
        Rule r = rules.get(worldId);
        if (r != null) return r;
        String t = template(worldId);
        return t.isEmpty() ? null : rules.get(t);
    }

    /** The world whose register_world{ } a world follows (itself, its template, or itself if neither is registered). */
    public String ruleWorld(String worldId) {
        if (rules.containsKey(worldId)) return worldId;
        String t = template(worldId);
        return !t.isEmpty() && rules.containsKey(t) ? t : worldId;
    }

    /** A copy's template id ("" if the world isn't a copy). Read from its folder once, then kept. */
    public String template(String worldId) {
        return templates.computeIfAbsent(worldId, id -> {
            Path file = folder(id).resolve(TEMPLATE_FILE);
            try {
                return Files.isRegularFile(file) ? Files.readString(file, StandardCharsets.UTF_8).trim() : "";
            } catch (IOException e) {
                SilentErrors.drop(e);
                return "";
            }
        });
    }

    /** copy_world{ } made a copy: its template is the source's template, or the source itself. Worker thread. */
    static void writeTemplate(Path copyFolder, String template) throws IOException {
        Files.writeString(copyFolder.resolve(TEMPLATE_FILE), template + "\n", StandardCharsets.UTF_8);
    }

    /** A world's folder changed on disk (copied into, deleted): its template is read again. */
    void forgetTemplate(String worldId) {
        templates.remove(worldId);
    }

    /**
     * Every register_world{ } of this load at once (a wire list of tables, each with file and line). Worlds that are
     * new are created; generator fields are written into each world's settings; worlds with load = true are loaded;
     * gamerules go into every loaded world that follows a rule. Gives back the problems, one per line: "error|warning
     * TAB file TAB line TAB message". {@code worlds}: for busy checks and folders.
     */
    public String declare(Object wire, Worlds worlds) {
        List<String> problems = new ArrayList<>();
        Map<String, Rule> next = new LinkedHashMap<>();
        Wire.Table list = (Wire.Table) wire;
        for (Object o : list.array) {
            Wire.Table t = (Wire.Table) o;
            String file = String.valueOf(t.hash.remove("file")), line = String.valueOf(t.hash.remove("line"));
            Fields a = new Fields("register_world{}", t);
            try {
                String id = Worlds.fullId("register_world{}", "the world", a.text("id", null));
                // FORMAT: the same world registered twice
                if (next.containsKey(id)) throw new IllegalArgumentException("register_world{}: \"" + Worlds.shortId(id)
                        + "\" is registered twice");
                Rule r = one(a, id, worlds, warning -> problems.add("warning\t" + file + "\t" + line + "\t" + warning));
                next.put(id, r);
            } catch (RuntimeException e) {
                problems.add("error\t" + file + "\t" + line + "\t" + (e.getMessage() != null ? e.getMessage() : e.toString()));
            }
        }
        rules = Map.copyOf(next);
        for (ServerLevel level : server().getAllLevels()) applyGamerules(level);
        placed.restart(next.values().stream().anyMatch(r -> !r.entities.isEmpty()));
        return String.join("\n", problems);
    }

    private Rule one(Fields a, String id, Worlds worlds, java.util.function.Consumer<String> warn) {
        String what = "register_world{}";
        GameType mode = a.choice("game_mode", GAME_MODES, GameType.SURVIVAL);
        String group = a.text("inventory", PlayerGroups.DEFAULT);
        // FORMAT: an empty inventory group name
        if (group.isBlank()) throw a.wrong("inventory", "a group name like \"arena\"", group);
        double[] spawn = spawn(a);
        Map<GameRule<?>, Object> gamerules = gamerules(a);
        boolean load = a.bool("load", true);
        boolean entering = a.bool("has_entering", false), leaving = a.bool("has_leaving", false);
        Generation gen = generation(a, warn);
        List<PlacedEntities.Spot> entities = PlacedEntities.spots(a);
        a.done();

        worlds.refuseBusy(what, id);
        ServerLevel loaded = server().getLevel(key(id));
        boolean main = loaded != null && loaded.dimension() == Level.OVERWORLD;
        Path folder = folder(id);
        boolean exists = loaded != null || Files.isDirectory(folder);
        if (gen.given && main) {
            // FORMAT: generator fields on the main world
            throw new IllegalArgumentException(what + ": the main world's generator comes from server.properties "
                    + "(level-type, generator-settings, level-seed); remove generator, dimension, seed, biome, layers and structures here");
        }
        if (gen.given || !exists) {
            WorldGenSettings old = exists ? readSettings(id) : null;
            WorldGenSettings desired = gen.build(old);
            if (old == null || !same(old, desired)) {
                if (loaded != null) loaded.getDataStorage().set(WorldGenSettings.TYPE, desired); // saved with the world, used at its next load
                else writeSettings(folder, desired);
            }
        }
        if (loaded == null && load) {
            World world = WorldCreator.ofKey(NamespacedKey.fromString(id)).environment(environment(id)).createWorld();
            // FORMAT: Paper didn't load a registered world
            if (world == null) throw new IllegalStateException(what + ": Paper didn't load \"" + Worlds.shortId(id) + "\"");
            if (!exists && gen.isVoid) world.setSpawnLocation(0, 64, 0); // vanilla would pick the bottom of the void
        }
        return new Rule(id, mode, group, spawn, gamerules, entering, leaving, entities);
    }

    /** forced_spawn: false (or missing), or { x, y, z, yaw, pitch } (Lua made it from a vec3 or location). */
    private static double[] spawn(Fields a) {
        Object raw = a.raw("forced_spawn");
        if (raw == null || Boolean.FALSE.equals(raw)) return null;
        List<Object> l = a.list("forced_spawn");
        double[] out = new double[5];
        for (int i = 0; i < 5; i++) out[i] = a.number(l.get(i), "forced_spawn");
        return out;
    }

    /** gamerules = { keep_inventory = true, ... }: ids from the game's own gamerule registry (also modify_world{ }). */
    static Map<GameRule<?>, Object> gamerules(Fields a) {
        Fields g = a.table("gamerules");
        Map<GameRule<?>, Object> out = new LinkedHashMap<>();
        if (g == null) return out;
        Wire.Table t = (Wire.Table) a.raw("gamerules");
        for (Map.Entry<Object, Object> e : t.hash.entrySet()) {
            String name = String.valueOf(e.getKey());
            Identifier rid = Identifier.tryParse(name.contains(":") ? name : "minecraft:" + name);
            GameRule<?> rule = rid == null ? null : BuiltInRegistries.GAME_RULE.getValue(rid);
            if (rule == null) {
                List<String> names = new ArrayList<>();
                for (Identifier known : BuiltInRegistries.GAME_RULE.keySet()) names.add(Worlds.shortId(known.toString()));
                List<String> close = Fields.closeNames(name, names);
                // FORMAT: unknown gamerule, with close names
                throw new IllegalArgumentException(a.what() + ": gamerules: unknown gamerule \"" + name + "\""
                        + (close.isEmpty() ? "" : " (did you mean " + String.join(", ", close) + "?)"));
            }
            Object v = e.getValue();
            String text = v instanceof Boolean b ? b.toString() : v instanceof Number n && n.doubleValue() == Math.rint(n.doubleValue())
                    ? Long.toString(n.longValue()) : null;
            var parsed = text == null ? null : rule.deserialize(text).result().orElse(null);
            // FORMAT: a gamerule value of the wrong kind
            if (parsed == null) throw g.wrong(name, rule.valueClass() == Boolean.class ? "true or false" : "a whole number", v);
            g.raw(name); // read, so done() knows it
            out.put(rule, parsed);
        }
        g.done();
        return out;
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private void applyGamerules(ServerLevel level) {
        Rule r = rule(level.dimension().identifier().toString());
        if (r == null) return;
        for (Map.Entry<GameRule<?>, Object> e : r.gamerules.entrySet()) {
            GameRule rule = e.getKey();
            if (!e.getValue().equals(level.getGameRules().get(rule))) level.getGameRules().set(rule, e.getValue(), level);
        }
    }

    // ---- generator settings ----

    /** The generator fields of one registration, checked; built into settings once the old ones are known. */
    private static final class Generation {
        boolean given, isVoid;
        String generator; // null: keep the old one
        LevelStem dimension; // null: keep the old type
        JsonArray layers;
        String biome;
        Long seed;
        Boolean structures;

        WorldGenSettings build(WorldGenSettings old) {
            var registries = server().registryAccess();
            var stems = registries.lookupOrThrow(Registries.LEVEL_STEM);
            LevelStem oldStem = old != null ? old.dimensions().dimensions().get(LevelStem.OVERWORLD) : null;
            LevelStem base = dimension != null ? dimension : oldStem != null ? oldStem : stems.getValue(LevelStem.OVERWORLD);
            Holder<DimensionType> type = base.type();
            ChunkGenerator chunkGenerator;
            String g = generator != null ? generator : oldStem == null ? "normal" : null;
            if (g == null) {
                chunkGenerator = oldStem.generator();
            } else if (g.equals("dimension")) {
                chunkGenerator = (dimension != null ? dimension : stems.getValue(LevelStem.OVERWORLD)).generator();
            } else {
                JsonObject settings = new JsonObject();
                if (g.equals("void") || g.equals("flat")) {
                    settings.add("layers", layers != null ? layers : g.equals("void") ? new JsonArray() : Worlds.defaultFlatLayers());
                    settings.addProperty("biome", biome != null ? biome : g.equals("void") ? "minecraft:the_void" : "minecraft:plains");
                    settings.addProperty("features", false);
                    settings.addProperty("lakes", false);
                }
                String levelType = g.equals("void") ? "flat" : g;
                WorldDimensions made = new DedicatedServerProperties.WorldDimensionData(settings, levelType).create(registries);
                chunkGenerator = made.dimensions().get(LevelStem.OVERWORLD).generator();
            }
            boolean flatLike = "void".equals(g) || "flat".equals(g);
            WorldOptions options = old != null ? old.options() : new WorldOptions(WorldOptions.randomSeed(), !flatLike, false);
            if (seed != null) options = options.withSeed(java.util.OptionalLong.of(seed));
            if (structures != null) options = options.withStructures(structures);
            LevelStem stem = new LevelStem(type, chunkGenerator);
            Map<ResourceKey<LevelStem>, LevelStem> map = new LinkedHashMap<>();
            map.put(LevelStem.OVERWORLD, stem);
            map.put(LevelStem.NETHER, stem);
            map.put(LevelStem.END, stem);
            return new WorldGenSettings(options, new WorldDimensions(map));
        }
    }

    private static Generation generation(Fields a, java.util.function.Consumer<String> warn) {
        String what = "register_world{}";
        Generation g = new Generation();
        Map<String, String> generators = new LinkedHashMap<>();
        for (String name : GENERATORS) generators.put(name, name);
        g.generator = a.has("generator") ? a.choice("generator", generators, null) : null;
        if (a.has("dimension")) {
            String text = a.text("dimension", null);
            Identifier id = Identifier.tryParse(text.contains(":") ? text : "minecraft:" + text);
            var stems = server().registryAccess().lookupOrThrow(Registries.LEVEL_STEM);
            g.dimension = id == null ? null : stems.getValue(id);
            if (g.dimension == null) {
                List<String> names = new ArrayList<>();
                for (Identifier known : stems.keySet()) names.add(Worlds.shortId(known.toString()));
                List<String> close = Fields.closeNames(text, names);
                // FORMAT: unknown dimension, with close names and where datapack ones come from
                throw new IllegalArgumentException(what + ": unknown dimension \"" + text + "\" (vanilla's: overworld, "
                        + "the_nether, the_end; a datapack's from data/<namespace>/dimension/<name>.json)"
                        + (close.isEmpty() ? "" : " (did you mean " + String.join(", ", close) + "?)"));
            }
        }
        boolean flatLike = "void".equals(g.generator) || "flat".equals(g.generator);
        g.isVoid = "void".equals(g.generator);
        if (a.has("biome")) {
            // FORMAT: biome with a generator that picks its own (a warning: it is ignored)
            if (!flatLike) warn.accept(what + ": biome is ignored: it only works with generator \"void\" or \"flat\"");
            else g.biome = Worlds.biome(what, a.text("biome", null));
        }
        if (a.has("layers")) {
            // FORMAT: layers with a generator other than flat (a warning: they are ignored)
            if (!"flat".equals(g.generator)) warn.accept(what + ": layers are ignored: they only work with generator \"flat\"");
            else g.layers = Worlds.layers(what, a.list("layers"));
        }
        g.seed = Worlds.seed(a);
        g.structures = a.has("structures") ? a.bool("structures", false) : null;
        g.given = g.generator != null || g.dimension != null || g.seed != null || g.structures != null;
        return g;
    }

    /** Whether two settings are the same once written (compared as vanilla writes them). */
    private static boolean same(WorldGenSettings a, WorldGenSettings b) {
        return encode(a).equals(encode(b));
    }

    private static Tag encode(WorldGenSettings s) {
        return WorldGenSettings.CODEC.encodeStart(RegistryOps.create(NbtOps.INSTANCE, server().registryAccess()), s).getOrThrow();
    }

    /** A world folder's world_gen_settings.dat as vanilla reads it; null if missing or unreadable. */
    private static WorldGenSettings readSettings(String id) {
        return LevelStorageSource.readExistingSavedData(server().storageSource, key(id), server().registryAccess(),
                WorldGenSettings.TYPE).result().orElse(null);
    }

    /** Writes world_gen_settings.dat into a world folder, as vanilla's saved data is written (data + DataVersion). */
    static void writeSettings(Path folder, WorldGenSettings settings) {
        Path file = WorldGenSettings.TYPE.id().withSuffix(".dat").resolveAgainst(folder.resolve("data"));
        CompoundTag root = new CompoundTag();
        root.put("data", encode(settings));
        NbtUtils.addCurrentDataVersion(root);
        try {
            Files.createDirectories(file.getParent());
            Path fresh = Files.createTempFile(file.getParent(), "world_gen_settings-", ".dat");
            NbtIo.writeCompressed(root, fresh);
            if (Files.exists(file)) Util.safeReplaceFile(file, fresh, file.resolveSibling(file.getFileName() + "_old"));
            else Files.move(fresh, file);
        } catch (IOException e) {
            // FORMAT: the generator settings couldn't be written
            throw new IllegalStateException("register_world{}: can't write the generator settings: " + e.getMessage());
        }
    }

    /** A copy's new seed (copy_world{ seed = }): main thread, before anyone loads the copy. */
    static void changeSeed(String id, long seed) {
        WorldGenSettings old = readSettings(id);
        // FORMAT: copy_world{} seed on a world without generator settings
        if (old == null) throw new IllegalStateException("copy_world{}: the copy has no generator settings to change the seed in");
        writeSettings(folder(id), new WorldGenSettings(old.options().withSeed(java.util.OptionalLong.of(seed)), old.dimensions()));
    }

    /** Paper's environment for a world, from its saved dimension type (sky and spawners follow it). */
    private static World.Environment environment(String id) {
        WorldGenSettings s = readSettings(id);
        LevelStem stem = s == null ? null : s.dimensions().dimensions().get(LevelStem.OVERWORLD);
        if (stem == null) return World.Environment.NORMAL;
        if (stem.type().is(BuiltinDimensionTypes.NETHER)) return World.Environment.NETHER;
        if (stem.type().is(BuiltinDimensionTypes.END)) return World.Environment.THE_END;
        return World.Environment.NORMAL;
    }

    private static ResourceKey<Level> key(String id) {
        return ResourceKey.create(Registries.DIMENSION, Identifier.parse(id));
    }

    private static Path folder(String id) {
        return server().storageSource.getDimensionPath(key(id));
    }

    // ---- players getting into worlds ----

    /** Turns the player listeners on, once per plugin run. {@code calls}: Engine's way into Lua. */
    public void listen(Plugin plugin, Calls calls) {
        this.calls = calls;
        Listener l = new Listener() {
        };
        var pm = Bukkit.getPluginManager();
        pm.registerEvent(WorldLoadEvent.class, l, EventPriority.MONITOR,
                (x, e) -> applyGamerules(((CraftWorld) ((WorldLoadEvent) e).getWorld()).getHandle()), plugin);
        pm.registerEvent(PlayerTeleportEvent.class, l, EventPriority.MONITOR, (x, e) -> {
            PlayerTeleportEvent t = (PlayerTeleportEvent) e;
            if (t.isCancelled() || t.getTo().getWorld() == t.getFrom().getWorld()) return;
            Location from = t.getFrom();
            PlayerGroups.rememberLast(handle(t.getPlayer()), Nms.worldIdOf(from.getWorld()), from.getX(), from.getY(),
                    from.getZ(), from.getYaw(), from.getPitch());
            causes.put(t.getPlayer().getUniqueId(), switch (t.getCause()) {
                case NETHER_PORTAL, END_PORTAL, END_GATEWAY -> "portal";
                default -> "teleport";
            });
        }, plugin, true);
        pm.registerEvent(PlayerChangedWorldEvent.class, l, EventPriority.MONITOR, (x, e) -> {
            PlayerChangedWorldEvent c = (PlayerChangedWorldEvent) e;
            UUID uuid = c.getPlayer().getUniqueId();
            if (respawnFrom.containsKey(uuid)) return; // the respawn's end does it
            String cause = causes.remove(uuid);
            enter(handle(c.getPlayer()), Nms.worldIdOf(c.getFrom()), cause != null ? cause : "teleport");
        }, plugin);
        pm.registerEvent(PlayerDeathEvent.class, l, EventPriority.MONITOR, (x, e) -> {
            // PlayerDeathEvent shares EntityDeathEvent's handler list, so every mob's death arrives here too
            if (!(e instanceof PlayerDeathEvent death)) return;
            Player p = death.getPlayer();
            PlayerGroups.forgetLast(handle(p), Nms.worldIdOf(p.getWorld()));
        }, plugin);
        pm.registerEvent(PlayerRespawnEvent.class, l, EventPriority.NORMAL, (x, e) -> {
            PlayerRespawnEvent r = (PlayerRespawnEvent) e;
            Player p = r.getPlayer();
            String died = Nms.worldIdOf(p.getWorld());
            respawnFrom.put(p.getUniqueId(), died);
            if (r.isBedSpawn() || r.isAnchorSpawn()) return; // the group's own respawn point
            Rule rule = rule(died);
            ServerLevel level = server().getLevel(key(died));
            if (rule == null || level == null) return; // unregistered: vanilla's respawn
            r.setRespawnLocation(arrival(level, rule.spawn, null));
        }, plugin);
        pm.registerEvent(com.destroystokyo.paper.event.player.PlayerPostRespawnEvent.class, l, EventPriority.MONITOR, (x, e) -> {
            Player p = ((com.destroystokyo.paper.event.player.PlayerPostRespawnEvent) e).getPlayer();
            String from = respawnFrom.remove(p.getUniqueId());
            causes.remove(p.getUniqueId());
            enter(handle(p), from, "respawn");
        }, plugin);
        pm.registerEvent(PlayerJoinEvent.class, l, EventPriority.LOWEST, (x, e) -> {
            Player p = ((PlayerJoinEvent) e).getPlayer();
            enter(handle(p), null, p.hasPlayedBefore() ? "join" : "first_join");
        }, plugin);
        pm.registerEvent(org.bukkit.event.player.PlayerQuitEvent.class, l, EventPriority.MONITOR, (x, e) -> {
            UUID uuid = ((org.bukkit.event.player.PlayerQuitEvent) e).getPlayer().getUniqueId();
            causes.remove(uuid);
            respawnFrom.remove(uuid);
        }, plugin);
    }

    private static ServerPlayer handle(Player p) {
        return ((CraftPlayer) p).getHandle();
    }

    /**
     * A player got into their current world. {@code from}: the world they came from (null at join; the same world
     * after a respawn there). Leaving runs only when the world changed.
     */
    private void enter(ServerPlayer p, String from, String cause) {
        // Joined on the death screen: nothing is swapped into a dead player (a group's health would bring them back
        // without respawning); the respawn that follows gets them into the world.
        if (p.isDeadOrDying()) return;
        String world = p.level().dimension().identifier().toString();
        boolean changed = from != null && !from.equals(world);
        if (changed) {
            Rule old = rule(from);
            if (old != null && old.hasLeaving) calls.call("leaving", p.getUUID(), from, world, cause);
        }
        Rule r = rule(world);
        PlayerGroups.swap(p, r != null ? r.group : PlayerGroups.DEFAULT);
        if (r == null) return;
        if (p.gameMode() != r.gameMode) p.setGameMode(r.gameMode, org.bukkit.event.player.PlayerGameModeChangeEvent.Cause.PLUGIN, null);
        if (r.spawn != null && (cause.equals("join") || cause.equals("first_join") || cause.equals("portal"))) {
            p.getBukkitEntity().teleport(arrival(p.level(), r.spawn, null));
        }
        if (r.hasEntering) calls.call("entering", p.getUUID(), world, from, cause);
    }

    /**
     * Where someone arrives in a world when no exact place is given (teleport{ world = }, respawn): the forced spawn,
     * else (players) the last location there, else the world's spawn.
     */
    Location arrival(ServerLevel level, double[] spawn, ServerPlayer player) {
        World w = level.getWorld();
        if (spawn != null) return new Location(w, spawn[0], spawn[1], spawn[2], (float) spawn[3], (float) spawn[4]);
        if (player != null) {
            double[] last = PlayerGroups.last(player, level.dimension().identifier().toString());
            if (last != null) return new Location(w, last[0], last[1], last[2], (float) last[3], (float) last[4]);
        }
        return w.getSpawnLocation();
    }

    /** teleport{ world = } without a location: where the entity arrives (see {@link #arrival}). */
    public Location arrival(ServerLevel level, net.minecraft.world.entity.Entity e) {
        Rule r = rule(level.dimension().identifier().toString());
        return arrival(level, r != null ? r.spawn : null, e instanceof ServerPlayer sp ? sp : null);
    }

    /** The group of a world (for p.inventory{ world = }): its rule's, else "default". */
    public String group(String worldId) {
        Rule r = rule(worldId);
        return r != null ? r.group : PlayerGroups.DEFAULT;
    }

    /** Every group named by a registration (for errors). */
    public Set<String> groups() {
        Set<String> out = new HashSet<>();
        out.add(PlayerGroups.DEFAULT);
        for (Rule r : rules.values()) out.add(r.group);
        return out;
    }
}
