package io.github.kupfermeister.lullaby.nms;

import io.github.kupfermeister.lullaby.debug.Profiler;
import io.github.kupfermeister.lullaby.debug.SilentErrors;
import com.mojang.datafixers.util.Pair;
import com.mojang.serialization.Codec;
import com.mojang.serialization.DataResult;
import com.mojang.serialization.DynamicOps;
import io.netty.channel.Channel;
import io.netty.channel.ChannelDuplexHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelPipeline;
import io.netty.channel.ChannelPromise;
import io.papermc.paper.event.server.ServerResourcesReloadedEvent;
import io.github.kupfermeister.lullaby.lua.Wire;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.shorts.Short2ObjectOpenHashMap;
import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.RecordComponent;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntFunction;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderSet;
import net.minecraft.core.MappedRegistry;
import net.minecraft.core.Registry;
import net.minecraft.core.SectionPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.particles.BlockParticleOption;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.HandlerNames;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundAddEntityPacket;
import net.minecraft.network.protocol.game.ClientboundBlockUpdatePacket;
import net.minecraft.network.protocol.game.ClientboundBundlePacket;
import net.minecraft.network.protocol.game.ClientboundForgetLevelChunkPacket;
import net.minecraft.network.protocol.game.ClientboundLevelChunkPacketData;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.network.protocol.game.ClientboundBlockDestructionPacket;
import net.minecraft.network.protocol.game.ClientboundLevelEventPacket;
import net.minecraft.network.protocol.game.ClientboundLevelParticlesPacket;
import net.minecraft.network.protocol.game.ClientboundRemoveEntitiesPacket;
import net.minecraft.network.protocol.game.ClientboundRespawnPacket;
import net.minecraft.network.protocol.game.ClientboundSectionBlocksUpdatePacket;
import net.minecraft.network.protocol.game.ClientboundTeleportEntityPacket;
import net.minecraft.network.protocol.game.ClientboundSetEntityDataPacket;
import net.minecraft.network.protocol.game.ClientboundSoundPacket;
import net.minecraft.network.syncher.EntityDataSerializers;
import net.minecraft.network.syncher.SynchedEntityData;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.tags.TagKey;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.component.Tool;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.SoundType;
import net.minecraft.world.level.block.state.BlockBehaviour;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Property;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.PalettedContainerFactory;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.entity.PositionMoveRotation;
import org.bukkit.Bukkit;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.world.WorldInitEvent;
import org.bukkit.plugin.Plugin;

/**
 * Custom blocks ({@code lullaby:...}) and changed vanilla blocks, declared with {@code register_block{ }}.
 *
 * <p><b>New blocks are real.</b> Minecraft only takes new blocks before any world exists, so they are put into
 * vanilla's block list (the block registry) by force while the plugin loads ({@link #loadLedger}). On the server they
 * are real blocks in every way: events, /setblock, saving, pistons, explosions, other plugins' registry lookups see
 * them as themselves. Scripts run later, so Lullaby keeps every declared block in a ledger, {@code
 * plugins/lullaby/blocks.txt}: a block declared for the first time exists from the next server start on (the
 * declaration says so), and a block whose declaration is gone stays as it was (an orphan), so placed blocks are kept
 * until its line is deleted from the ledger.
 *
 * <p>Each new block has a <i>carrier</i> (a vanilla block state): it copies all of the carrier's settings and tags
 * but not the carrier's Java behaviour (a plain block for now). Block fields (hardness, sound, loot, ...: {@link
 * BlockFields}) can be set on new and vanilla blocks. Every block may have an <i>appearance</i>: the vanilla state the
 * players' games are shown (default: the carrier, or the vanilla block itself), <i>particles</i> (the state its break
 * and hit particles show, default the carrier / itself, false: none), and an <i>entity</i> (a blueprint shown at each
 * such block to each player who gets the block: packets only, never a real entity).
 *
 * <ul>
 * <li><b>The disk.</b> A new block is saved as its carrier with one extra property, {@code
 * stone[lullaby=lullaby:ruby_ore]} (plus its own properties as {@code lullaby.<name>}); without Lullaby vanilla reads
 * plain stone (it skips properties it doesn't know). Needs Lullaby's chunk codec in each world ({@link #worldCreated},
 * before the world loads a chunk) and Paper's anti-xray off.</li>
 * <li><b>The players' games.</b> They only know vanilla's blocks. A hook in each player's pipeline ({@link
 * ClientHook}) puts the appearance into every packet that shows a block (chunks, block updates, block displays,
 * endermen's block) and spawns and removes the entities shown at blocks with the chunks. No effect is made up
 * (except a break_sound or hit_sound table, jft's choice: vanilla's sound packet at the block): only vanilla's own packets
 * go out, with a field changed or not at all. The break event (level event 2001) and
 * block particle packets carry a block state: the effect state (particles field; a new block's carrier) goes in
 * there, so the game plays that state's particles and break sound; particles = false drops them. The hit events
 * vanilla's server sends while someone mines (2019: particles, 2020: particles and hit sound; 26.x sends them to
 * everyone, the miner too) carry only a position and face: the game takes the particles and sound from the block it
 * shows there; particles = false drops them, break_sound and hit_sound turn 2001 into the particles-only 2014 and 2020
 * into 2019.</li>
 * <li><b>Mining.</b> The game works out mining speed from the block it is shown. With {@code custom_hardness} on,
 * the server does all mining ({@link BreakSpeed}). With it off, a block whose appearance mines differently is
 * refused (red error) and shown as itself.</li>
 * <li><b>Bukkit.</b> Its Material list is fixed (a Java enum): {@code getType()} gives the carrier's. Paper's block
 * registry (BlockType) does have the new block.</li>
 * </ul>
 *
 * <p>Threads: registration at plugin load and declarations at script load, on the main thread. {@link #maps} is
 * swapped whole and read by Netty's threads; each player's {@link ClientHook} keeps its own entity ids on its
 * player's Netty thread.
 */
public final class CustomBlocks {

    /** A registered new block. carrier: as registered this run (a changed carrier needs a restart). */
    public record Custom(String id, Block block, BlockState carrier) {
    }

    /**
     * One entity shown at each block: its name (null: none; modify_entity{ } on a block_part finds it by name), its type and
     * entity data (from a blueprint), and where it sits from the block's
     * center (x, y, z in blocks) as the block faces north (facing property) or stands at rotation 0 (rotation property).
     */
    record Part(String name, EntityType<?> type, List<SynchedEntityData.DataValue<?>> data, double x, double y, double z) {
    }

    /** A Part placed for one block state: the offset and the entity's yaw and pitch turned with the block. */
    record Placed(String name, EntityType<?> type, List<SynchedEntityData.DataValue<?>> data, double x, double y, double z, float yaw, float pitch) {
    }

    /**
     * What the hooks need, swapped whole. Arrays by vanilla's state number. look: the state the game is shown.
     * effect: the state put into vanilla's break event (2001) and block particle packets instead (its particles and
     * sound), or -1: those packets aren't sent (particles = false). noHit: vanilla's hit events (2019, 2020) for
     * this block aren't sent (they carry only a position and face, so they can't be changed, only dropped).
     * breakSound / hitSound (null: vanilla's): the break event goes out as vanilla's particles-only break event (2014,
     * same block state field) and the hit event with sound (2020) as vanilla's particles-only one (2019, same fields);
     * a sound other than SILENT is then sent as vanilla's sound packet at the block (break_sound / hit_sound tables).
     * attach: the entities shown at each block of the state (null: none).
     */
    record Maps(int[] look, int[] effect, boolean[] noHit, Packets.BlockSound[] breakSound, Packets.BlockSound[] hitSound,
            Placed[][] attach) {
        boolean changes(int id) {
            return id >= 0 && id < look.length && look[id] != id;
        }

        int effect(int id) {
            return id >= 0 && id < effect.length ? effect[id] : id;
        }

        boolean noHit(int id) {
            return id >= 0 && id < noHit.length && noHit[id];
        }

        Packets.BlockSound breakSound(int id) {
            return id >= 0 && id < breakSound.length ? breakSound[id] : null;
        }

        Packets.BlockSound hitSound(int id) {
            return id >= 0 && id < hitSound.length ? hitSound[id] : null;
        }

        Placed[] attach(int id) {
            return id >= 0 && id < attach.length ? attach[id] : null;
        }
    }

    private static final Map<String, Custom> BY_ID = new LinkedHashMap<>();
    private static final Map<Block, Custom> BY_BLOCK = new IdentityHashMap<>();
    /** Ledger lines as on disk: id → { carrier text, appearance text }. */
    private static final Map<String, String[]> LEDGER = new LinkedHashMap<>();
    /** Block → the state its states are shown as. */
    private static Map<Block, BlockState> appearance = new IdentityHashMap<>();
    /** Block → particles state (Optional.empty(): none), when not the default. */
    private static Map<Block, Optional<BlockState>> particles = new IdentityHashMap<>();
    /** Block → its tags when a declaration set them (also again after each data pack reload). */
    private static Map<Block, List<TagKey<Block>>> tags = new IdentityHashMap<>();
    /** Block → the entities shown at each of its blocks, when a declaration gives them. */
    private static Map<Block, List<Part>> entities = new IdentityHashMap<>();
    /** Block → its break or hit sound (break_sound / hit_sound), when not vanilla's. */
    private static Map<Block, Packets.BlockSound> breakSounds = Map.of(), hitSounds = Map.of();
    private static volatile Maps maps;
    /** World → its own block fields (register_world{ blocks = }); main thread. */
    private static Map<ResourceKey<Level>, WorldBlocks> worldBlocks = Map.of();
    /** World → the maps built with its own fields over the server-wide ones; main thread. */
    private static Map<ResourceKey<Level>, Maps> worldMaps = Map.of();
    /** Loaded world → the maps its players get when not the server-wide ones (a copy: its template's); hooks read it. */
    private static volatile Map<ResourceKey<Level>, Maps> levelMaps = Map.of();
    private static Path ledgerFile;
    private static final String NAME = "lullaby_custom_blocks"; // the hook's name in a player's network pipeline
    private static final String KEY = "lullaby"; // the extra property on disk
    private static final Listener LISTENER = new Listener() { };
    /** Entity numbers for shown entities, from the top down (vanilla counts up from 1, so they never meet). */
    private static final AtomicInteger IDS = new AtomicInteger(Integer.MAX_VALUE);

    private CustomBlocks() {
    }

    public static Custom byBlock(Block block) {
        return BY_BLOCK.get(block);
    }

    /** The state's part of that name (register_block{ } entity), or null. Any thread. */
    static Placed part(BlockState state, String name) {
        Maps m = maps;
        Placed[] parts = m == null ? null : m.attach(Block.getId(state));
        if (parts != null && name != null) for (Placed p : parts) if (name.equals(p.name)) return p;
        return null;
    }

    /** The names of the state's named parts, in the order register_block{ } gave them. */
    static List<String> partNames(BlockState state) {
        Maps m = maps;
        Placed[] parts = m == null ? null : m.attach(Block.getId(state));
        List<String> out = new ArrayList<>();
        if (parts != null) for (Placed p : parts) if (p.name != null) out.add(p.name);
        return out;
    }

    /**
     * A part changes (BlockParts): for every player in the world, {@code change} gets what that game was told about
     * the part before (null: nothing, as register_block{ } gives it) and gives the part after. The hook remembers it
     * and, if its game shows the part, sends vanilla's entity data packet. Main thread.
     */
    static void changePart(ServerLevel level, BlockPos pos, String name,
            java.util.function.Function<List<SynchedEntityData.DataValue<?>>, BlockParts.Result> change) {
        BlockPos at = pos.immutable();
        for (ServerPlayer player : level.players()) {
            Channel channel = player.connection.connection.channel;
            if (channel == null) continue;
            ChannelHandlerContext ctx = channel.pipeline().context(NAME);
            if (ctx == null || !(ctx.handler() instanceof ClientHook hook)) continue;
            BlockParts.Result r = change.apply(hook.told(at, name));
            hook.remember(at, name, r.keep());
            channel.eventLoop().execute(() -> hook.partChanged(ctx, at, name, r));
        }
    }

    // ---- per-world hardness (register_world{ blocks = }), with custom_hardness on ----

    /** world → hardness by state number (NaN: the block's own). Swapped whole at each load; main thread reads it. */
    private static Map<ResourceKey<Level>, float[]> worldHardness = Map.of();

    /** The world's hardness table: its own, or (a copy) its template's; null if none. Main thread. */
    private static float[] hardnessIn(Level level) {
        float[] h = worldHardness.get(level.dimension());
        if (h != null || worldHardness.isEmpty() || WorldRules.instance == null) return h;
        String id = level.dimension().identifier().toString(), ruled = WorldRules.instance.ruleWorld(id);
        return ruled.equals(id) ? null : worldHardness.get(Nms.worldKey(ruled));
    }

    /** Whether the state has another hardness in that world than its own. Main thread. */
    public static boolean hasWorldHardness(Level level, BlockState state) {
        float[] h = hardnessIn(level);
        int id = Block.getId(state);
        return h != null && id >= 0 && id < h.length && !Float.isNaN(h[id]);
    }

    /**
     * Mining progress per tick, as vanilla works it out (BlockBehaviour.getDestroyProgress: the player's speed on the
     * block over its hardness, over 30 with the right tool for drops or 100 without; hardness -1 never), with the
     * world's hardness instead of the block's when register_world{ blocks = } gives one (a copy: its template's). Vanilla has no other way to
     * take a hardness per world, so this is its formula with that one input changed. Main thread.
     */
    public static float destroyProgress(BlockState state, ServerPlayer player, BlockPos pos) {
        float[] h = hardnessIn(player.level());
        int id = Block.getId(state);
        if (h == null || id < 0 || id >= h.length || Float.isNaN(h[id])) return state.getDestroyProgress(player, player.level(), pos);
        float hardness = h[id];
        if (hardness == -1.0F) return 0.0F;
        int modifier = player.hasCorrectToolForDrops(state) ? 30 : 100;
        return player.getDestroySpeed(state) / hardness / modifier;
    }

    // ---- the ledger and registration (plugin load, main thread, before any world) --------------------------------

    // FORMAT: blocks.txt, the ledger. Lines: id TAB carrier TAB appearance (vanilla's block state text); # comments.
    private static final String LEDGER_HEAD = """
            # Lullaby's new blocks (register_block{ } in scripts writes this file; don't change it while the server runs).
            # Each line: id, carrier, appearance (TAB between). A block here exists from server start on, even when no script
            # declares it anymore, so placed ones are kept. Delete its line and restart to remove it: it then loads as its carrier.
            """;

    /** Registers every block in the ledger. Problems are logged and skip that line; the rest still load. */
    public static void loadLedger(Path dataFolder, org.slf4j.Logger log) {
        ledgerFile = dataFolder.resolve("blocks.txt");
        if (!Files.exists(ledgerFile)) return;
        List<String> lines;
        try {
            lines = Files.readAllLines(ledgerFile, StandardCharsets.UTF_8);
        } catch (IOException e) {
            log.error("Lullaby could not read {}; no new blocks this run", ledgerFile, e); // FORMAT
            return;
        }
        for (String line : lines) {
            if (line.isBlank() || line.startsWith("#")) continue;
            String[] p = line.split("\t");
            try {
                if (p.length != 3) throw new IllegalArgumentException("needs id, carrier and appearance");
                BlockState carrier = vanillaState(p[1], "carrier");
                BlockState look = vanillaState(p[2], "appearance");
                Custom c = register(p[0], carrier);
                appearance.put(c.block, look);
                LEDGER.put(c.id, new String[] {p[1], p[2]});
            } catch (RuntimeException e) {
                log.error("Lullaby: blocks.txt line \"{}\": {}", line, e.getMessage()); // FORMAT
            }
        }
        buildMaps();
    }

    private static BlockState vanillaState(String text, String what) {
        BlockState state = Block.stateById(Nms.blockStateParse(text));
        if (BY_BLOCK.containsKey(state.getBlock())) throw new IllegalArgumentException(what + " must be a vanilla block, got " + text);
        return state;
    }

    /** Puts one new block into vanilla's block registry. Its settings are copied from the carrier's block. */
    private static Custom register(String id, BlockState carrier) {
        Identifier key = Identifier.parse(id);
        if (key.getNamespace().equals("minecraft")) throw new IllegalArgumentException("a new block can't be minecraft:, got " + id);
        if (BuiltInRegistries.BLOCK.containsKey(key)) throw new IllegalArgumentException("block " + id + " exists already");
        MappedRegistry<Block> registry = (MappedRegistry<Block>) BuiltInRegistries.BLOCK;
        Block block;
        try {
            Field frozen = MappedRegistry.class.getDeclaredField("frozen");
            Field intrusive = MappedRegistry.class.getDeclaredField("unregisteredIntrusiveHolders");
            Field temporary = MappedRegistry.class.getDeclaredField("temporaryUnfrozenMap");
            frozen.setAccessible(true);
            intrusive.setAccessible(true);
            temporary.setAccessible(true);
            frozen.setBoolean(registry, false);
            intrusive.set(registry, new IdentityHashMap<>());
            try {
                ResourceKey<Block> rk = ResourceKey.create(Registries.BLOCK, key);
                block = new Block(BlockBehaviour.Properties.ofFullCopy(carrier.getBlock()).setId(rk));
                Registry.register(registry, rk, block);
            } finally {
                intrusive.set(registry, null);
                frozen.setBoolean(registry, true);
                ((Map<?, ?>) temporary.get(registry)).clear();
            }
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Lullaby bug: can't open vanilla's block registry on this version (" + e + ")", e);
        }
        for (BlockState state : block.getStateDefinition().getPossibleStates()) {
            Block.BLOCK_STATE_REGISTRY.add(state);
            state.initCache();
        }
        bindTags(block, carrierTags(carrier.getBlock()));
        setBukkitMaterial(block, carrier);
        copyLoot(block, carrier.getBlock());
        Custom custom = new Custom(key.toString(), block, carrier);
        BY_ID.put(custom.id, custom);
        BY_BLOCK.put(block, custom);
        return custom;
    }

    private static List<TagKey<Block>> carrierTags(Block carrier) {
        try {
            return carrier.builtInRegistryHolder().tags().toList();
        } catch (IllegalStateException | NullPointerException notBoundYet) {
            SilentErrors.drop(notBoundYet);
            return List.of(); // before the data packs are loaded; serverLoaded binds them again
        }
    }

    private static void bindTags(Block block, List<TagKey<Block>> list) {
        try {
            Method bind = Holder.Reference.class.getDeclaredMethod("bindTags", java.util.Collection.class);
            bind.setAccessible(true);
            bind.invoke(block.builtInRegistryHolder(), list);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Lullaby bug: can't set a block's tags on this version (" + e + ")", e);
        }
    }

    /**
     * Tags of every new and changed block: a new block gets its carrier's, a declaration's tags replace them (vanilla
     * blocks too). Vanilla only fills tags from data packs, which never name new blocks and undo Lullaby's changes,
     * so this runs again after each data pack reload.
     */
    private static void applyTags() {
        for (Custom c : BY_ID.values()) if (!tags.containsKey(c.block)) bindTags(c.block, carrierTags(c.carrier.getBlock()));
        for (Map.Entry<Block, List<TagKey<Block>>> e : tags.entrySet()) bindTags(e.getKey(), e.getValue());
    }

    /** A new block drops what its carrier drops (vanilla would give it its own, empty, loot table lullaby:blocks/...). */
    private static void copyLoot(Block block, Block carrier) {
        try {
            Field f = BlockBehaviour.class.getDeclaredField("drops");
            f.setAccessible(true);
            f.set(block, f.get(carrier));
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Lullaby bug: can't set a new block's loot table on this version (" + e + ")", e);
        }
    }
    /** Paper keeps each state's Bukkit Material in a field; a new block's states get their carrier's. */
    private static void setBukkitMaterial(Block block, BlockState carrier) {
        try {
            Field f = BlockState.class.getDeclaredField("cachedMaterial");
            f.setAccessible(true);
            for (BlockState state : block.getStateDefinition().getPossibleStates()) f.set(state, carrier.getBukkitMaterial());
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Lullaby bug: can't set a new block's Bukkit type on this version (" + e + ")", e);
        }
    }

    // ---- declarations (each script load, main thread) ---------------------------------------------------------

    private record Decl(String id, String carrier, String appearance, String file, String line, Object fields) {
    }

    private static final List<Decl> PENDING = new ArrayList<>();

    /** A world's own declaration (register_world{ blocks = }): its fields carry world. */
    private static boolean isWorldDecl(Decl d) {
        return d.fields instanceof Wire.Table t && new Fields("register_block{}", t).has("world");
    }

    /** One register_block{ } while scripts load (texts may be empty; fields: the wire table of block fields or null). */
    public static void addDecl(String id, String carrier, String appearance, String file, String line, Object fields) {
        PENDING.add(new Decl(id, carrier, appearance, file, line, fields));
    }

    /**
     * All register_block{ } of this load at once. Gives back the problems, one per line: "error|warning TAB file
     * TAB line TAB message". Every changed block goes back to vanilla first, then the declarations apply again; what
     * needs a restart (new blocks, other carriers) goes into the ledger. {@code customHardness}: config custom_hardness.
     */
    public static String declare(boolean customHardness, IntFunction<Object> slots) {
        List<Decl> decls = new ArrayList<>(PENDING);
        PENDING.clear();
        List<String> problems = new ArrayList<>();
        BlockFields.restoreAll();
        Map<Block, BlockState> look = new IdentityHashMap<>();
        Map<Block, Optional<BlockState>> parts = new IdentityHashMap<>();
        Map<Block, List<TagKey<Block>>> newTags = new IdentityHashMap<>();
        Map<Block, List<Part>> ents = new IdentityHashMap<>();
        Map<Block, Packets.BlockSound> bSounds = new IdentityHashMap<>(), hSounds = new IdentityHashMap<>();
        Set<String> seen = new HashSet<>();
        Map<ResourceKey<Level>, float[]> wh = new HashMap<>();
        Map<ResourceKey<Level>, WorldBlocks> wb = new HashMap<>();
        boolean ledgerChanged = false;
        // Groups first, so a more exact declaration wins over them: "*" (every block), then "#tag" (file order),
        // then single blocks. The sort keeps file order inside each kind. A world's own (register_world{ blocks = })
        // come after all server-wide ones, in the same order, so they are checked against the block as it now is.
        decls.sort(java.util.Comparator.comparingInt(d -> (isWorldDecl(d) ? 3 : 0) + (d.id.equals("*") ? 0 : d.id.startsWith("#") ? 1 : 2)));
        for (Decl d : decls) {
            try {
                if (isWorldDecl(d)) {
                    String worldId = worldDecl(d, customHardness, slots, wh, wb, newTags);
                    if (!seen.add(d.id + " in " + worldId)) throw new IllegalArgumentException(d.id + " in " + worldId + " is declared twice");
                    continue;
                }
                if (d.id.equals("*") || d.id.startsWith("#")) {
                    if (!seen.add(d.id)) throw new IllegalArgumentException(d.id + " is declared twice");
                    group(d, customHardness, slots, problems, parts, newTags, ents, bSounds, hSounds, look);
                    continue;
                }
                Identifier key = Identifier.parse(d.id);
                String id = key.toString();
                if (!seen.add(id)) throw new IllegalArgumentException(id + " is declared twice");
                Custom c = BY_ID.get(id);
                Block vanilla = c == null ? BuiltInRegistries.BLOCK.getOptional(key).orElse(null) : null;
                Block block;
                BlockState own; // what the block is for its effects by default: the carrier or itself
                BlockState shown;
                if (c == null && vanilla != null) {
                    if (!d.carrier.isEmpty()) throw new IllegalArgumentException(id + " is a vanilla block, so it is its own carrier (leave carrier out)");
                    block = vanilla;
                    own = vanilla.defaultBlockState();
                    shown = d.appearance.isEmpty() ? null : vanillaState(d.appearance, "appearance");
                } else {
                    if (d.carrier.isEmpty()) throw new IllegalArgumentException(id + " is a new block: it needs carrier = a vanilla block state");
                    if (key.getNamespace().equals("minecraft")) {
                        throw new IllegalArgumentException(id + " is not a vanilla block; a new block needs its own namespace, like lullaby:" + key.getPath());
                    }
                    BlockState carrier = vanillaState(d.carrier, "carrier");
                    String carrierText = Nms.blockStateText(Block.getId(carrier));
                    BlockState a = d.appearance.isEmpty() ? carrier : vanillaState(d.appearance, "appearance");
                    BlockState fromGroup = d.appearance.isEmpty() && c != null ? look.get(c.block) : null; // "*" / "#tag" appearance
                    String appearanceText = Nms.blockStateText(Block.getId(a));
                    String[] old = LEDGER.get(id);
                    if (old == null || !old[0].equals(carrierText) || !old[1].equals(appearanceText)) {
                        LEDGER.put(id, new String[] {carrierText, appearanceText});
                        ledgerChanged = true;
                    }
                    if (c == null) {
                        problems.add(problem("warning", d, id + " is new: restart the server so it exists (Minecraft only takes new blocks at start)."));
                        continue;
                    }
                    if (c.carrier != carrier) {
                        problems.add(problem("warning", d, id + ": the carrier changes from " + Nms.blockStateText(Block.getId(c.carrier))
                                + " to " + carrierText + " at the next server start; until then it stays."));
                    }
                    block = c.block;
                    own = c.carrier;
                    shown = fromGroup != null ? fromGroup : a;
                }
                if (d.fields != null) {
                    Fields f = new Fields("register_block{}", d.fields);
                    Optional<BlockState> part = null;
                    if (f.has("particles")) {
                        Object v = f.raw("particles");
                        part = Boolean.FALSE.equals(v) ? Optional.empty()
                                : Optional.of(vanillaState(v instanceof String s ? s : String.valueOf(v), "particles"));
                    }
                    List<TagKey<Block>> t = readTags(f);
                    List<Part> at = f.has("entity") ? parts(f, slots) : null;
                    Packets.BlockSound breakSound = blockSound(f, "break_sound"), hitSound = blockSound(f, "hit_sound");
                    BlockFields.apply(block, f); // checks every block field before writing any
                    List<String> known = new ArrayList<>(BlockFields.writableNames());
                    known.addAll(OWN_FIELDS);
                    f.only(known);
                    if (breakSound != null) bSounds.put(block, breakSound);
                    if (hitSound != null) hSounds.put(block, hitSound);
                    if (part != null) parts.put(block, part);
                    if (t != null) newTags.put(block, t);
                    if (at != null) ents.put(block, at);
                }
                // Mining check: what the game is shown against what the block really is (after its fields).
                BlockState showing = shown != null ? shown : (c != null ? c.carrier : own);
                String mismatch = mining(block.defaultBlockState(), showing, newTags.getOrDefault(block, null));
                if (!customHardness && mismatch != null) {
                    problems.add(problem("error", d, id + " looks like " + Nms.blockStateText(Block.getId(showing)) + ", but " + mismatch
                            + HARDNESS_OFF + " its fields and tags are not used and it is shown as " + (c == null ? "itself." : "its carrier.")));
                    BlockFields.restore(block);
                    newTags.remove(block);
                    showing = c != null ? c.carrier : null;
                }
                // A state of the block itself counts when the script gave it (appearance = "red_mushroom_block[up=true]":
                // every state of the block is shown as that one, so its other states are free for new blocks).
                if (showing != null && (showing.getBlock() != block || showing == shown)) look.put(block, showing);
            } catch (RuntimeException e) {
                String msg = e.getMessage() == null ? String.valueOf(e) : e.getMessage();
                problems.add(problem("error", d, msg.startsWith("register_block{}") ? msg : "register_block{}: " + msg));
            }
        }
        // Orphans: registered blocks no script declares now keep their last appearance (checked like declared ones).
        for (Custom c : BY_ID.values()) {
            if (look.containsKey(c.block) || seen.contains(c.id)) continue;
            BlockState a = appearance.getOrDefault(c.block, c.carrier);
            if (!customHardness && mining(c.block.defaultBlockState(), a, null) != null) a = c.carrier;
            look.put(c.block, a);
        }
        for (Custom c : BY_ID.values()) look.putIfAbsent(c.block, c.carrier); // a new block is always shown as something vanilla
        if (ledgerChanged) writeLedger(problems);
        boolean changed = !look.equals(appearance) || !ents.equals(entities) || !wb.equals(worldBlocks);
        worldBlocks = Map.copyOf(wb);
        appearance = look;
        particles = parts;
        tags = newTags;
        entities = ents;
        breakSounds = bSounds;
        hitSounds = hSounds;
        worldHardness = Map.copyOf(wh);
        applyTags();
        buildMaps();
        if (changed) resendChunks();
        return String.join("\n", problems);
    }

    /**
     * A group declaration: "*" (every block, new ones too) or "#tag" (every block in that block tag as the data packs
     * give it, before Lullaby's own tags). Its fields go onto each block; later declarations (other groups, then
     * single blocks) write over the fields they give. An appearance shows every block of the group as that state (a
     * single block's own appearance wins). No carrier: that is per block. With
     * custom_hardness off, blocks that would then mine at another speed than the game thinks get none of the fields,
     * and one error names how many and the first few.
     */
    private static void group(Decl d, boolean customHardness, IntFunction<Object> slots, List<String> problems,
                              Map<Block, Optional<BlockState>> parts, Map<Block, List<TagKey<Block>>> newTags,
                              Map<Block, List<Part>> ents, Map<Block, Packets.BlockSound> bSounds, Map<Block, Packets.BlockSound> hSounds,
                              Map<Block, BlockState> look) {
        if (!d.carrier.isEmpty()) {
            throw new IllegalArgumentException(d.id + " is a group of blocks: it takes no carrier (give it per block)");
        }
        List<Block> targets = groupTargets(d.id);
        BlockState groupShown = d.appearance.isEmpty() ? null : vanillaState(d.appearance, "appearance");
        if ((d.fields == null && groupShown == null) || targets.isEmpty()) return;
        Fields f = new Fields("register_block{}", d.fields == null ? new Wire.Table() : d.fields);
        Optional<BlockState> part = null;
        if (f.has("particles")) {
            Object v = f.raw("particles");
            part = Boolean.FALSE.equals(v) ? Optional.empty()
                    : Optional.of(vanillaState(v instanceof String s ? s : String.valueOf(v), "particles"));
        }
        List<TagKey<Block>> t = readTags(f);
        List<Part> at = f.has("entity") ? parts(f, slots) : null;
        Packets.BlockSound breakSound = blockSound(f, "break_sound"), hitSound = blockSound(f, "hit_sound");
        List<String> wrong = new ArrayList<>();
        boolean first = true;
        for (Block b : targets) {
            BlockFields.apply(b, f); // checks every block field before writing any (the first block finds every mistake)
            if (first) {
                List<String> known = new ArrayList<>(BlockFields.writableNames());
                known.addAll(OWN_FIELDS);
                f.only(known);
                first = false;
            }
            if (!customHardness) {
                Custom c = BY_BLOCK.get(b);
                BlockState showing = groupShown != null ? groupShown : c != null ? appearance.getOrDefault(b, c.carrier) : b.defaultBlockState();
                if (mining(b.defaultBlockState(), showing, t) != null) {
                    BlockFields.restore(b);
                    wrong.add(BuiltInRegistries.BLOCK.getKey(b).toString());
                    continue;
                }
            }
            if (breakSound != null) bSounds.put(b, breakSound);
            if (hitSound != null) hSounds.put(b, hitSound);
            if (part != null) parts.put(b, part);
            if (t != null) newTags.put(b, t);
            if (at != null) ents.put(b, at);
            if (groupShown != null) look.put(b, groupShown);
        }
        if (!wrong.isEmpty()) {
            problems.add(problem("error", d, d.id + ": " + wrong.size() + " of its " + targets.size() + " blocks would mine at another speed than"
                    + " the game thinks (" + String.join(", ", wrong.subList(0, Math.min(5, wrong.size()))) + (wrong.size() > 5 ? ", ..." : "")
                    + "). §bcustom_hardness is off in the config§r: until it is on, those blocks get none of its fields."));
        }
    }


    /** "*": every block but air; "#tag": every block in that tag as the data packs give it. */
    private static List<Block> groupTargets(String id) {
        List<Block> targets = new ArrayList<>();
        if (id.equals("*")) {
            for (Block b : BuiltInRegistries.BLOCK) if (!b.defaultBlockState().isAir()) targets.add(b); // air is no block to change
            return targets;
        }
        Identifier tid = Identifier.tryParse(id.substring(1));
        if (tid == null) throw new IllegalArgumentException(id + " is not a block tag id like #minecraft:stairs");
        TagKey<Block> tag = TagKey.create(Registries.BLOCK, tid);
        if (BuiltInRegistries.BLOCK.get(tag).isEmpty()) throw new IllegalArgumentException(id + " is no block tag (data packs give none by that id)");
        for (Block b : BuiltInRegistries.BLOCK) if (BlockFields.originalTags(b).contains(tag)) targets.add(b);
        return targets;
    }

    /** One world's own register_block{ } fields (register_world{ blocks = }), over the server-wide ones. */
    private record WorldBlocks(Map<Block, BlockState> look, Map<Block, Optional<BlockState>> parts, Map<Block, List<Part>> ents,
                               Map<Block, Packets.BlockSound> breakSounds, Map<Block, Packets.BlockSound> hitSounds) {
        WorldBlocks() {
            this(new IdentityHashMap<>(), new IdentityHashMap<>(), new IdentityHashMap<>(), new IdentityHashMap<>(), new IdentityHashMap<>());
        }
    }

    /** The fields register_world{ blocks = } takes: what is sent to the games or worked out by Lullaby itself, so it can differ per world. */
    private static final List<String> WORLD_FIELDS = List.of("world", "particles", "entity", "break_sound", "hit_sound", "hardness");

    /**
     * register_world{ blocks = { [id] = { ... } } } (sent as a register_block{ } with world): a block or group in one
     * world only. Takes what Lullaby puts into the packets of the players in that world (appearance, particles,
     * break_sound, hit_sound, entity) and the hardness (only the server uses it: its mining, with custom_hardness on).
     * Vanilla's block fields and tags are one value in the game's block for every world, so they stay in
     * register_block{ }. Gives back the world's id.
     */
    private static String worldDecl(Decl d, boolean customHardness, IntFunction<Object> slots,
                                    Map<ResourceKey<Level>, float[]> wh, Map<ResourceKey<Level>, WorldBlocks> wb,
                                    Map<Block, List<TagKey<Block>>> newTags) {
        Fields f = new Fields("register_block{}", d.fields);
        Object w = f.raw("world");
        String worldId = Worlds.fullId("register_world{}", "the world", w instanceof String s ? s : null);
        String where = d.id + " in " + worldId;
        // FORMAT: a server-wide field in register_world{ blocks = }
        if (!d.carrier.isEmpty()) throw new IllegalArgumentException(where + ": carrier is one for the whole server (give it in register_block{ })");
        boolean group = d.id.equals("*") || d.id.startsWith("#");
        List<String> serverWide = new ArrayList<>(BlockFields.writableNames());
        serverWide.add("tags");
        for (String k : serverWide) {
            if (!WORLD_FIELDS.contains(k) && f.has(k)) {
                throw new IllegalArgumentException(where + ": " + k + " is one value for the whole server, kept in the game's block itself"
                        + " (set it in register_block{ }); per world: appearance, particles, break_sound, hit_sound, entity, hardness");
            }
        }
        List<Block> targets;
        if (group) {
            targets = groupTargets(d.id);
        } else {
            Identifier key = Identifier.parse(d.id);
            Block b = BY_ID.containsKey(key.toString()) ? BY_ID.get(key.toString()).block : BuiltInRegistries.BLOCK.getOptional(key).orElse(null);
            if (b == null) throw new IllegalArgumentException(d.id + " is no block yet (a new block exists after the next server start)");
            targets = List.of(b);
        }
        BlockState shown = d.appearance.isEmpty() ? null : vanillaState(d.appearance, "appearance");
        Optional<BlockState> part = null;
        if (f.has("particles")) {
            Object v = f.raw("particles");
            part = Boolean.FALSE.equals(v) ? Optional.empty()
                    : Optional.of(vanillaState(v instanceof String s ? s : String.valueOf(v), "particles"));
        }
        List<Part> at = f.has("entity") ? parts(f, slots) : null;
        Packets.BlockSound breakSound = blockSound(f, "break_sound"), hitSound = blockSound(f, "hit_sound");
        boolean hasHardness = f.has("hardness");
        float hardness = (float) f.number("hardness", 0);
        f.only(WORLD_FIELDS);
        if (hasHardness && !customHardness) {
            throw new IllegalArgumentException(where + ": a hardness per world needs custom_hardness = true in the config"
                    + " (then the server does all mining, so only the server must know it)");
        }
        Set<Block> wrong = java.util.Collections.newSetFromMap(new IdentityHashMap<>());
        if (shown != null && !customHardness) {
            for (Block b : targets) {
                String mismatch = mining(b.defaultBlockState(), shown, newTags.getOrDefault(b, null));
                if (mismatch == null) continue;
                if (!group) throw new IllegalArgumentException(where + " looks like " + Nms.blockStateText(Block.getId(shown)) + ", but " + mismatch
                        + HARDNESS_OFF + " it is shown as everywhere else.");
                wrong.add(b);
            }
        }
        WorldBlocks own = wb.computeIfAbsent(Nms.worldKey(worldId), k -> new WorldBlocks());
        for (Block b : targets) {
            if (shown != null && !wrong.contains(b)) own.look.put(b, shown);
            if (part != null) own.parts.put(b, part);
            if (at != null) own.ents.put(b, at);
            if (breakSound != null) own.breakSounds.put(b, breakSound);
            if (hitSound != null) own.hitSounds.put(b, hitSound);
        }
        if (hasHardness) {
            float[] h = wh.computeIfAbsent(Nms.worldKey(worldId), k -> {
                float[] a = new float[Block.BLOCK_STATE_REGISTRY.size()];
                java.util.Arrays.fill(a, Float.NaN);
                return a;
            });
            for (Block b : targets) for (BlockState s : b.getStateDefinition().getPossibleStates()) h[Block.getId(s)] = hardness;
        }
        if (!wrong.isEmpty()) {
            List<String> names = new ArrayList<>();
            for (Block b : wrong) if (names.size() < 5) names.add(BuiltInRegistries.BLOCK.getKey(b).toString());
            throw new IllegalArgumentException(where + ": " + wrong.size() + " of its " + targets.size() + " blocks would mine at another speed"
                    + " than the game thinks with that appearance (" + String.join(", ", names) + (wrong.size() > 5 ? ", ..." : "")
                    + "). §bcustom_hardness is off in the config§r: until it is on, those blocks keep their look (its other fields apply).");
        }
        return worldId;
    }
    /** Lullaby's own register_block{ } fields (not vanilla block fields, see BlockFields). */
    private static final List<String> OWN_FIELDS = List.of("particles", "tags", "entity", "break_sound", "hit_sound");

    /** The tags field: a list of block tag ids ("#" in front or not), or null if not given. */
    private static List<TagKey<Block>> readTags(Fields f) {
        if (!f.has("tags")) return null;
        List<TagKey<Block>> t = new ArrayList<>();
        for (Object o : f.list("tags")) {
            Identifier tid = o instanceof String s ? Identifier.tryParse(s.startsWith("#") ? s.substring(1) : s) : null;
            if (tid == null) throw f.wrong("tags", "a list of block tag ids like { \"mineable/pickaxe\" }", o);
            t.add(TagKey.create(Registries.BLOCK, tid));
        }
        return t;
    }

    /**
     * The entities shown at each block (Lua sends a list of { blueprint = its fields, offset = vec3 or nil, name = text
     * or nil }): each
     * blueprint made once into a vanilla entity to read its data.
     */
    private static List<Part> parts(Fields f, IntFunction<Object> slots) {
        List<Part> out = new ArrayList<>();
        List<Object> list = f.list("entity");
        for (int i = 0; i < list.size(); i++) {
            Fields e = new Fields("register_block{}: entity[" + (i + 1) + "]", list.get(i));
            double[] offset = e.has("offset") ? e.vec3("offset") : new double[3];
            String name = e.text("name", null);
            for (Part p : out) {
                // FORMAT: two parts of one block with the same name
                if (name != null && name.equals(p.name)) throw new IllegalArgumentException(e.what() + ": the name " + name + " is used twice");
            }
            Fields b = e.table("blueprint");
            e.done();
            String what = e.what();
            EntityType<?> type = Entities.type(b, what);
            ServerLevel level = MinecraftServer.getServer().overworld();
            Entity body = Entities.create(type, new Entities.Place(level, 0, 0, 0, 0, 0), what);
            for (Runnable change : Entities.prepare(b, body, slots, true, true)) change.run();
            b.done();
            List<SynchedEntityData.DataValue<?>> data = body.getEntityData().getNonDefaultValues();
            out.add(new Part(name, type, data == null ? List.of() : List.copyOf(data), offset[0], offset[1], offset[2]));
        }
        return out;
    }

    /** break_sound / hit_sound: missing or true: vanilla's (null); false: silent; a table: that sound. */
    private static Packets.BlockSound blockSound(Fields f, String field) {
        Object v = f.raw(field);
        if (v == null || Boolean.TRUE.equals(v)) return null;
        if (Boolean.FALSE.equals(v)) return Packets.BlockSound.SILENT;
        if (v instanceof Wire.Table t && t.kind < 0) return Packets.blockSound(f.table(field));
        if (v instanceof String s) {
            // a block id: that block's vanilla break or hit sound, at the volume and pitch the game plays it with
            // (break event 2001: (volume + 1) / 2, pitch × 0.8; ClientLevel.playBreakingSound: (volume + 1) / 8, pitch × 0.5)
            Identifier id = Identifier.tryParse(s);
            Block b = id == null ? null : BuiltInRegistries.BLOCK.getOptional(id).orElse(null);
            if (b != null) {
                SoundType st = (SoundType) BlockFields.original(b.defaultBlockState(), "sound");
                boolean hit = field.equals("hit_sound");
                SoundEvent e = hit ? st.getHitSound() : st.getBreakSound();
                return new Packets.BlockSound(BuiltInRegistries.SOUND_EVENT.wrapAsHolder(e), SoundSource.BLOCKS,
                        (st.getVolume() + 1.0F) / (hit ? 8.0F : 2.0F), st.getPitch() * (hit ? 0.5F : 0.8F), false, 0);
            }
        }
        throw f.wrong(field, "true, false, a block id (its sound) or a sound like { sound = \"block.glass.break\" }", v);
    }

    private static final String HARDNESS_OFF = ", so the game would mine it at another speed than the server."
            + " §bcustom_hardness is off in the config§r: until it is on or the appearance mines the same,";

    private static String problem(String kind, Decl d, String message) {
        return kind + "\t" + d.file + "\t" + d.line + "\t" + message.replace('\n', ' ');
    }

    /**
     * Why the game, shown {@code look}, would mine the real block {@code real} at another speed, or null. Vanilla's
     * inputs that depend on the block (getDestroyProgress): its hardness, whether it needs the right tool for drops,
     * and every tool's rules (read from every item's tool component, so no list of tags is written here). The game's
     * side is vanilla's original values (BlockFields.original), the server's the real ones now. {@code realTags}:
     * tags the declaration sets (null: the block's current ones).
     */
    private static String mining(BlockState real, BlockState look, List<TagKey<Block>> realTags) {
        float hr = real.getDestroySpeed(EmptyBlockGetter.INSTANCE, BlockPos.ZERO);
        float hl = (Float) BlockFields.original(look, "hardness");
        if (hr != hl) return "its hardness is " + BlockFields.floatText(hr) + " and the appearance's is " + BlockFields.floatText(hl);
        boolean tr = real.requiresCorrectToolForDrops(), tl = (Boolean) BlockFields.original(look, "requires_tool");
        if (tr != tl) return (tr ? "it needs" : "it doesn't need") + " the right tool and the appearance " + (tl ? "does" : "doesn't");
        List<TagKey<Block>> rt = realTags != null ? realTags : real.getBlock().builtInRegistryHolder().tags().toList();
        List<TagKey<Block>> lt = BlockFields.originalTags(look.getBlock());
        for (Item item : BuiltInRegistries.ITEM) {
            Tool tool = item.components().get(DataComponents.TOOL);
            if (tool == null) continue;
            for (Tool.Rule rule : tool.rules()) {
                boolean a = inSet(rule.blocks(), real.getBlock(), rt), b = inSet(rule.blocks(), look.getBlock(), lt);
                if (a != b) return BuiltInRegistries.ITEM.getKey(item) + " mines " + (a ? "it" : "the appearance") + " differently than " + (a ? "the appearance" : "it");
            }
        }
        return null;
    }

    private static boolean inSet(HolderSet<Block> set, Block b, List<TagKey<Block>> tagsOfB) {
        Optional<TagKey<Block>> tag = set.unwrapKey();
        return tag.isPresent() ? tagsOfB.contains(tag.get()) : set.contains(b.builtInRegistryHolder());
    }

    /**
     * Rebuilds what the hooks read. For each state: the appearance number; the effect state (the particles field, a
     * new block's carrier, a vanilla block itself; -1: none); whether hit events are dropped; its break and hit sound;
     * its entities, turned with the state's facing or rotation.
     */
    private static void buildMaps() {
        maps = buildMaps(appearance, particles, entities, breakSounds, hitSounds);
        Map<ResourceKey<Level>, Maps> own = new HashMap<>();
        for (Map.Entry<ResourceKey<Level>, WorldBlocks> e : worldBlocks.entrySet()) {
            WorldBlocks w = e.getValue();
            own.put(e.getKey(), buildMaps(over(appearance, w.look), over(particles, w.parts), over(entities, w.ents),
                    over(breakSounds, w.breakSounds), over(hitSounds, w.hitSounds)));
        }
        worldMaps = Map.copyOf(own);
        resolveLevelMaps();
    }

    /** The server-wide map with one world's entries over it. */
    private static <V> Map<Block, V> over(Map<Block, V> all, Map<Block, V> world) {
        if (world.isEmpty()) return all;
        Map<Block, V> out = new IdentityHashMap<>(all);
        out.putAll(world);
        return out;
    }

    /**
     * Which maps each loaded world's players get: its own (register_world{ blocks = }), a copy its template's, else
     * none (the server-wide ones). Worked out on the main thread (a copy's template is read from its folder), at
     * each load and when a world loads, so the players' hooks only look it up.
     */
    private static void resolveLevelMaps() {
        Map<ResourceKey<Level>, Maps> out = new HashMap<>();
        if (!worldMaps.isEmpty() && MinecraftServer.getServer() != null) {
            for (ServerLevel level : MinecraftServer.getServer().getAllLevels()) {
                Maps m = worldMaps.get(level.dimension());
                if (m == null && WorldRules.instance != null) {
                    String id = level.dimension().identifier().toString(), ruled = WorldRules.instance.ruleWorld(id);
                    if (!ruled.equals(id)) m = worldMaps.get(Nms.worldKey(ruled));
                }
                if (m != null) out.put(level.dimension(), m);
            }
        }
        levelMaps = Map.copyOf(out);
    }

    /** The maps for a player's game: those of the world the player is in. */
    private static Maps mapsFor(ServerPlayer player) {
        Map<ResourceKey<Level>, Maps> l = levelMaps;
        if (l.isEmpty()) return maps;
        return l.getOrDefault(player.level().dimension(), maps);
    }

    private static Maps buildMaps(Map<Block, BlockState> appearance, Map<Block, Optional<BlockState>> particles,
                                  Map<Block, List<Part>> entities, Map<Block, Packets.BlockSound> breakSounds,
                                  Map<Block, Packets.BlockSound> hitSounds) {
        int size = Block.BLOCK_STATE_REGISTRY.size();
        int[] look = new int[size], effect = new int[size];
        boolean[] noHit = new boolean[size];
        Packets.BlockSound[] breakSound = new Packets.BlockSound[size], hitSound = new Packets.BlockSound[size];
        Placed[][] attach = new Placed[size][];
        for (int i = 0; i < size; i++) look[i] = effect[i] = i;
        Set<Block> blocks = new HashSet<>(appearance.keySet());
        blocks.addAll(particles.keySet());
        blocks.addAll(entities.keySet());
        blocks.addAll(BY_BLOCK.keySet());
        blocks.addAll(BlockFields.changedBlocks());
        blocks.addAll(breakSounds.keySet());
        blocks.addAll(hitSounds.keySet());
        for (Block b : blocks) {
            BlockState shownAs = appearance.get(b);
            Custom c = BY_BLOCK.get(b);
            Optional<BlockState> part = particles.get(b);
            List<Part> at = entities.get(b);
            for (BlockState s : b.getStateDefinition().getPossibleStates()) {
                int id = Block.getId(s);
                BlockState shown = shownAs != null ? shownAs : s;
                look[id] = Block.getId(shown);
                BlockState p = part != null ? part.orElse(null) : (c != null ? c.carrier : s);
                effect[id] = p == null ? -1 : Block.getId(p);
                noHit[id] = p == null;
                breakSound[id] = breakSounds.get(b);
                hitSound[id] = hitSounds.get(b);
                attach[id] = at == null ? null : placed(at, s);
            }
        }
        return new Maps(look, effect, noHit, breakSound, hitSound, attach);
    }

    /**
     * The parts turned for one state. A "facing" property (vanilla's Direction values) turns them from north: east,
     * south, west a quarter turn each clockwise seen from above (offset and yaw), up and down tip them over (pitch 90
     * and -90: the north side goes up or down, offset turned the same way). A "rotation" property (0 to 15, signs, banners, heads) turns them clockwise
     * by 22.5 degrees per step from 0. A state with neither keeps them as given.
     */
    private static Placed[] placed(List<Part> parts, BlockState s) {
        double yaw = 0, pitch = 0;
        Property<?> facing = s.getBlock().getStateDefinition().getProperty("facing");
        Property<?> rotation = s.getBlock().getStateDefinition().getProperty("rotation");
        if (facing != null && s.getValue(facing) instanceof Direction d) {
            switch (d) {
                case UP -> pitch = 90;
                case DOWN -> pitch = -90;
                default -> yaw = d.get2DDataValue() * 90 - 180; // south 0, west 1, north 2, east 3: north → 0
            }
        } else if (rotation != null && s.getValue(rotation) instanceof Integer r) {
            yaw = r * 22.5;
        }
        double ry = Math.toRadians(yaw), rp = Math.toRadians(pitch);
        Placed[] out = new Placed[parts.size()];
        for (int i = 0; i < out.length; i++) {
            Part p = parts.get(i);
            // as a display entity draws itself (yaw, then pitch, as vanilla's fixed billboard): tip around the east-west
            // line first (pitch 90: the north side goes up), then turn clockwise seen from above
            double y = p.y * Math.cos(rp) - p.z * Math.sin(rp), z = p.y * Math.sin(rp) + p.z * Math.cos(rp);
            double x = p.x * Math.cos(ry) - z * Math.sin(ry);
            z = p.x * Math.sin(ry) + z * Math.cos(ry);
            out[i] = new Placed(p.name, p.type, p.data, x, y, z, (float) ((yaw % 360 + 360) % 360), (float) pitch);
        }
        return out;
    }

    private static void writeLedger(List<String> problems) {
        StringBuilder out = new StringBuilder(LEDGER_HEAD);
        for (Map.Entry<String, String[]> e : LEDGER.entrySet()) {
            out.append(e.getKey()).append('\t').append(e.getValue()[0]).append('\t').append(e.getValue()[1]).append('\n');
        }
        try {
            Path tmp = ledgerFile.resolveSibling("blocks.txt.tmp");
            Files.writeString(tmp, out, StandardCharsets.UTF_8);
            Files.move(tmp, ledgerFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            problems.add("error\tplugins/lullaby/blocks.txt\t-1\tcould not write the block ledger: " + e.getMessage());
        }
    }

    /** Sends every loaded chunk a player can see again (after appearances or entities changed on reload). */
    private static void resendChunks() {
        Map<org.bukkit.World, Set<Long>> done = new HashMap<>();
        for (org.bukkit.entity.Player p : Bukkit.getOnlinePlayers()) {
            org.bukkit.World w = p.getWorld();
            Set<Long> set = done.computeIfAbsent(w, k -> new HashSet<>());
            int r = p.getViewDistance(), cx = p.getLocation().getBlockX() >> 4, cz = p.getLocation().getBlockZ() >> 4;
            for (int x = cx - r; x <= cx + r; x++) {
                for (int z = cz - r; z <= cz + r; z++) {
                    if (w.isChunkLoaded(x, z) && set.add(((long) x << 32) ^ (z & 0xFFFFFFFFL))) w.refreshChunk(x, z);
                }
            }
        }
    }

    // ---- turning on (plugin enable, before the worlds load) ------------------------------------------------------

    /**
     * Puts Lullaby's chunk codec into each world as it is created (only when new blocks exist), the client hook into
     * each player, and the tags back after each data pack reload. Runs before the first world loads (Lullaby loads
     * at STARTUP for this).
     */
    public static void start(Plugin plugin, Path dataFolder) {
        if (ledgerFile == null) ledgerFile = dataFolder.resolve("blocks.txt");
        if (maps == null) buildMaps();
        if (!BY_ID.isEmpty()) {
            Bukkit.getPluginManager().registerEvent(WorldInitEvent.class, LISTENER, EventPriority.LOWEST, (l, e) -> {
                if (e instanceof WorldInitEvent init) worldCreated(((org.bukkit.craftbukkit.CraftWorld) init.getWorld()).getHandle());
            }, plugin);
            for (ServerLevel level : MinecraftServer.getServer().getAllLevels()) worldCreated(level);
        }
        Bukkit.getPluginManager().registerEvent(PlayerJoinEvent.class, LISTENER, EventPriority.LOWEST, (l, e) -> {
            if (e instanceof PlayerJoinEvent join) hook(((org.bukkit.craftbukkit.entity.CraftPlayer) join.getPlayer()).getHandle());
        }, plugin);
        Bukkit.getPluginManager().registerEvent(ServerResourcesReloadedEvent.class, LISTENER, EventPriority.MONITOR, (l, e) -> applyTags(), plugin);
        // a world loaded later (load_world{ }, copy_world{ }) gets its own or its template's register_world{ blocks = }
        Bukkit.getPluginManager().registerEvent(org.bukkit.event.world.WorldLoadEvent.class, LISTENER, EventPriority.LOWEST,
                (l, e) -> resolveLevelMaps(), plugin);
        for (ServerPlayer player : MinecraftServer.getServer().getPlayerList().getPlayers()) hook(player);
    }

    /** Data packs are loaded now (the server is up): the tags of the carriers can be read. */
    public static void serverLoaded() {
        BlockFields.checkNames();
        applyTags();
    }

    /** Swaps the world's chunk codec for block states with {@link #CODEC} (the world's field is final; reflection). */
    private static void worldCreated(Level level) {
        try {
            Field f = Level.class.getDeclaredField("palettedContainerFactory");
            f.setAccessible(true);
            PalettedContainerFactory old = (PalettedContainerFactory) f.get(level);
            RecordComponent[] parts = PalettedContainerFactory.class.getRecordComponents();
            Object[] values = new Object[parts.length];
            Class<?>[] types = new Class<?>[parts.length];
            for (int i = 0; i < parts.length; i++) {
                types[i] = parts[i].getType();
                values[i] = parts[i].getName().equals("blockStatesContainerCodec")
                        ? PalettedContainer.codecRW(CODEC, old.blockStatesStrategy(), old.defaultBlockState())
                        : parts[i].getAccessor().invoke(old);
            }
            f.set(level, PalettedContainerFactory.class.getDeclaredConstructor(types).newInstance(values));
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Lullaby bug: can't give a world Lullaby's chunk codec on this version (" + e + ")", e);
        }
    }

    // ---- the disk: carrier[lullaby=id] -------------------------------------------------------------------------

    /**
     * Vanilla's block state codec, except that a new block's state is written as its carrier with {@code lullaby=<id>}
     * (and its own properties as {@code lullaby.<name>}) and read back from that. An id that isn't registered (its
     * ledger line was deleted) reads as the carrier.
     */
    static final Codec<BlockState> CODEC = new Codec<>() {
        @Override
        public <T> DataResult<T> encode(BlockState state, DynamicOps<T> ops, T prefix) {
            Custom c = BY_BLOCK.get(state.getBlock());
            if (c == null) return BlockState.CODEC.encode(state, ops, prefix);
            return BlockState.FULL_CODEC.encodeStart(ops, c.carrier).flatMap(map -> {
                T props = ops.get(map, "properties").result().orElseGet(ops::emptyMap);
                props = ops.set(props, KEY, ops.createString(c.id));
                for (var e : state.getValues().toList()) {
                    props = ops.set(props, KEY + "." + e.property().getName(), ops.createString(e.valueName()));
                }
                return ops.mergeToPrimitive(prefix, ops.set(map, "properties", props));
            });
        }

        @Override
        public <T> DataResult<Pair<BlockState, T>> decode(DynamicOps<T> ops, T input) {
            Optional<T> props = ops.get(input, "properties").result();
            if (props.isPresent()) {
                Optional<String> id = ops.get(props.get(), KEY).flatMap(ops::getStringValue).result();
                if (id.isPresent()) {
                    Custom c = BY_ID.get(id.get());
                    if (c != null) {
                        BlockState state = c.block.defaultBlockState();
                        for (Property<?> p : c.block.getStateDefinition().getProperties()) {
                            Optional<String> v = ops.get(props.get(), KEY + "." + p.getName()).flatMap(ops::getStringValue).result();
                            if (v.isPresent()) state = with(state, p, v.get());
                        }
                        return DataResult.success(Pair.of(state, ops.empty()));
                    }
                }
            }
            return BlockState.CODEC.decode(ops, input);
        }
    };

    private static <T extends Comparable<T>> BlockState with(BlockState state, Property<T> p, String value) {
        return p.getValue(value).map(v -> state.setValue(p, v)).orElse(state);
    }

    // ---- the players' games -----------------------------------------------------------------------------------

    private static void hook(ServerPlayer player) {
        Channel channel = player.connection.connection.channel;
        if (channel == null) return;
        ChannelPipeline pipeline = channel.pipeline();
        if (pipeline.get(NAME) != null) return;
        try {
            // Right after the unbundler: the last of Lullaby's hooks on the way out, so packets the other hooks add
            // (fake blocks, break effects) pass here too. Bundles are still whole here.
            ClientHook h = new ClientHook(player);
            if (pipeline.get(HandlerNames.UNBUNDLER) != null) pipeline.addAfter(HandlerNames.UNBUNDLER, NAME, h);
            else if (pipeline.get(HandlerNames.PACKET_HANDLER) != null) pipeline.addBefore(HandlerNames.PACKET_HANDLER, NAME, h);
        } catch (NoSuchElementException | IllegalArgumentException ignored) {
            SilentErrors.drop(ignored);
            // closed in between
        }
    }

    /**
     * One per player; Netty's thread of that player only. Reads {@link #maps}; keeps the entity numbers it showed,
     * per chunk and block (packed positions), to remove them when the game forgets the chunk or the block changes.
     */
    private static final Profiler.Entry PROFILE_HOOK =
            Profiler.entry("packets: custom block looks and shown entities (register_block{ })", Profiler.Where.NETWORK);

    private static final class ClientHook extends ChannelDuplexHandler {
        private final ServerPlayer player;
        /** Chunk → block position → the entities shown there. */
        private final Long2ObjectOpenHashMap<Long2ObjectOpenHashMap<Shown>> shown = new Long2ObjectOpenHashMap<>();
        /**
         * Block position → part name → what this game was told by modify_entity{ } (BlockParts), kept while it shows
         * that entity: written on the main thread (so the next change builds on it), dropped on Netty's when the
         * entity goes or comes anew.
         */
        private final java.util.concurrent.ConcurrentHashMap<Long, Map<String, List<SynchedEntityData.DataValue<?>>>> told =
                new java.util.concurrent.ConcurrentHashMap<>();

        /** What this game was told about the part, or null (as register_block{ } gives it). Any thread. */
        List<SynchedEntityData.DataValue<?>> told(BlockPos pos, String name) {
            Map<String, List<SynchedEntityData.DataValue<?>>> at = told.get(pos.asLong());
            return at == null ? null : at.get(name);
        }

        /** Remembers what the game is told (null: as register_block{ } gives it). Main thread. */
        void remember(BlockPos pos, String name, List<SynchedEntityData.DataValue<?>> data) {
            if (data == null) {
                told.computeIfPresent(pos.asLong(), (k, at) -> {
                    Map<String, List<SynchedEntityData.DataValue<?>>> rest = new HashMap<>(at);
                    rest.remove(name);
                    return rest.isEmpty() ? null : Map.copyOf(rest);
                });
            } else {
                told.compute(pos.asLong(), (k, at) -> {
                    Map<String, List<SynchedEntityData.DataValue<?>>> next = at == null ? new HashMap<>() : new HashMap<>(at);
                    next.put(name, data);
                    return Map.copyOf(next);
                });
            }
        }

        /** The entities shown at one block: their ids, how they are placed, and the block they belong to. */
        private record Shown(int[] ids, Placed[] parts, Block block) {
        }

        ClientHook(ServerPlayer player) {
            this.player = player;
        }

        @Override
        public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) throws Exception {
            Maps m = maps == null ? null : mapsFor(player);
            if (m == null || !(msg instanceof Packet<?> p)) {
                super.write(ctx, msg, promise);
                return;
            }
            List<Packet<?>> after = new ArrayList<>(0);
            long t = Profiler.start();
            Packet<?> out = rewrite(p, m, after);
            Profiler.stop(PROFILE_HOOK, t);
            if (out != null) super.write(ctx, out, promise);
            else promise.setSuccess(); // dropped (particles = false): nothing goes out
            // What this hook adds (sounds, entities) goes out at once: a write alone waits for the next flush, which
            // can be several ticks later (hit sounds came in bursts). The packet it belongs to may itself be unflushed.
            if (!after.isEmpty()) {
                for (Packet<?> a : after) ctx.write(a);
                ctx.flush();
            }
        }

        @SuppressWarnings("unchecked")
        private Packet<?> rewrite(Packet<?> packet, Maps m, List<Packet<?>> after) {
            int[] look = m.look;
            switch (packet) {
                case ClientboundLevelChunkWithLightPacket chunk -> {
                    long[] at = rewriteChunk(chunk.chunkData(), m, player.level().getMinSectionY());
                    long key = ChunkKey(chunk.x(), chunk.z());
                    removeChunk(key, after);
                    for (long pos : at) spawn(key, BlockPos.of(pos).offset(chunk.x() << 4, 0, chunk.z() << 4), m, after);
                }
                case ClientboundForgetLevelChunkPacket f -> removeChunk(ChunkKey(f.pos().x(), f.pos().z()), after);
                case ClientboundRespawnPacket r -> { // the game forgets all entities
                    shown.clear();
                    told.clear();
                }
                case ClientboundBlockUpdatePacket u -> {
                    BlockPos pos = u.getPos();
                    blockChanged(pos, u.getBlockState(), m, after);
                    int id = Block.getId(u.getBlockState());
                    if (m.changes(id)) return new ClientboundBlockUpdatePacket(pos, Block.stateById(look[id]));
                }
                case ClientboundSectionBlocksUpdatePacket u -> {
                    boolean[] changed = {false};
                    Short2ObjectOpenHashMap<BlockState> out = new Short2ObjectOpenHashMap<>();
                    SectionPos[] section = {null};
                    u.runUpdates((pos, state) -> {
                        if (section[0] == null) section[0] = SectionPos.of(pos);
                        blockChanged(pos, state, m, after);
                        int id = Block.getId(state);
                        if (m.changes(id)) {
                            changed[0] = true;
                            state = Block.stateById(look[id]);
                        }
                        out.put(SectionPos.sectionRelativePos(pos), state);
                    });
                    if (changed[0]) return new ClientboundSectionBlocksUpdatePacket(section[0], out);
                }
                // Vanilla's break event (particles and sound of the state in its data): the effect state goes into
                // that field, or the packet is dropped. break_sound given: its type becomes vanilla's particles-only
                // break event (2014, the same block state field; vanilla's straw bed breaks this way), and a sound
                // table goes out after it as vanilla's sound packet at the block.
                // Vanilla's crack stage of another player's mining comes from the block's own hardness; a block with a
                // world's own hardness gets the server's stage in that field (BreakSpeed works it out).
                case ClientboundBlockDestructionPacket d when d.getProgress() >= 0 && BreakSpeed.stage(d.getId()) != null
                        && BreakSpeed.stage(d.getId()) != d.getProgress() -> {
                    return new ClientboundBlockDestructionPacket(d.getId(), d.getPos(), BreakSpeed.stage(d.getId()));
                }
                case ClientboundLevelEventPacket e when e.getType() == 2001 -> {
                    int fx = m.effect(e.getData());
                    if (fx == -1) return null;
                    Packets.BlockSound sound = m.breakSound(e.getData());
                    if (sound == null) {
                        if (fx != e.getData()) return new ClientboundLevelEventPacket(2001, e.getPos(), fx, e.isGlobalEvent());
                    } else {
                        if (sound.sound() != null) after.add(sound.at(e.getPos()));
                        return new ClientboundLevelEventPacket(2014, e.getPos(), fx, e.isGlobalEvent());
                    }
                }
                // Vanilla's hit events carry only a position and face: the game takes the particles and sound from the
                // block it shows there. They can be dropped, and hit_sound given turns the one with sound (2020) into
                // vanilla's particles-only one (2019, the same fields), a sound table going out after it.
                case ClientboundLevelEventPacket e when e.getType() == 2019 || e.getType() == 2020 -> {
                    BlockState real = stateAt(e.getPos());
                    if (real != null) {
                        int id = Block.getId(real);
                        if (m.noHit(id)) return null;
                        Packets.BlockSound sound = e.getType() == 2020 ? m.hitSound(id) : null;
                        if (sound != null) {
                            if (sound.sound() != null) after.add(sound.at(e.getPos()));
                            return new ClientboundLevelEventPacket(2019, e.getPos(), e.getData(), e.isGlobalEvent());
                        }
                    }
                }
                // Vanilla's block particle packets (landing dust, falling dust, ...): the effect state goes into their
                // state field, or the packet is dropped.
                case ClientboundLevelParticlesPacket p when p.particle() instanceof BlockParticleOption b
                        && m.effect(Block.getId(b.getState())) != Block.getId(b.getState()) -> {
                    int fx = m.effect(Block.getId(b.getState()));
                    if (fx == -1) return null;
                    return new ClientboundLevelParticlesPacket(new BlockParticleOption(b.getType(), Block.stateById(fx)), p.overrideLimiter(), p.alwaysShow(),
                            p.x(), p.y(), p.z(), p.xDist(), p.yDist(), p.zDist(), p.xMaxSpeed(), p.yMaxSpeed(), p.zMaxSpeed(), p.count(), p.randomizationType());
                }
                case ClientboundSetEntityDataPacket d -> {
                    List<SynchedEntityData.DataValue<?>> out = null;
                    List<SynchedEntityData.DataValue<?>> items = d.packedItems();
                    for (int i = 0; i < items.size(); i++) {
                        SynchedEntityData.DataValue<?> v = items.get(i);
                        SynchedEntityData.DataValue<?> nv = v;
                        if (v.serializer() == EntityDataSerializers.BLOCK_STATE && v.value() instanceof BlockState s && m.changes(Block.getId(s))) {
                            nv = new SynchedEntityData.DataValue<>(v.id(), EntityDataSerializers.BLOCK_STATE, Block.stateById(look[Block.getId(s)]));
                        } else if (v.serializer() == EntityDataSerializers.OPTIONAL_BLOCK_STATE && v.value() instanceof Optional<?> o
                                && o.orElse(null) instanceof BlockState s && m.changes(Block.getId(s))) {
                            nv = new SynchedEntityData.DataValue<>(v.id(), EntityDataSerializers.OPTIONAL_BLOCK_STATE, Optional.of(Block.stateById(look[Block.getId(s)])));
                        }
                        if (nv != v && out == null) out = new ArrayList<>(items);
                        if (out != null) out.set(i, nv);
                    }
                    if (out != null) return new ClientboundSetEntityDataPacket(d.id(), out);
                }
                case ClientboundBundlePacket bundle -> {
                    List<Packet<? super ClientGamePacketListener>> out = new ArrayList<>();
                    boolean changed = false;
                    for (Packet<? super ClientGamePacketListener> sub : bundle.subPackets()) {
                        Packet<? super ClientGamePacketListener> r = (Packet<? super ClientGamePacketListener>) rewrite(sub, m, after);
                        changed |= r != sub;
                        if (r != null) out.add(r);
                    }
                    if (changed) return new ClientboundBundlePacket(out);
                }
                default -> { }
            }
            return packet;
        }

        private BlockState stateAt(BlockPos pos) {
            LevelChunk chunk = player.level().getChunkIfLoaded(pos.getX() >> 4, pos.getZ() >> 4);
            return chunk == null ? null : chunk.getBlockState(pos);
        }

        private void spawn(long chunk, BlockPos pos, Maps m, List<Packet<?>> after) {
            BlockState real = stateAt(pos);
            if (real != null && m.attach(Block.getId(real)) != null) spawnAs(chunk, pos, real, m, after);
        }

        private void removeChunk(long chunk, List<Packet<?>> after) {
            Long2ObjectOpenHashMap<Shown> ids = shown.remove(chunk);
            if (ids == null || ids.isEmpty()) return;
            for (long pos : ids.keySet()) told.remove(pos);
            it.unimi.dsi.fastutil.ints.IntArrayList all = new it.unimi.dsi.fastutil.ints.IntArrayList();
            for (Shown at : ids.values()) all.addElements(all.size(), at.ids);
            after.add(new ClientboundRemoveEntitiesPacket(all.toIntArray()));
        }

        /**
         * A block update at pos. Vanilla also sends one when nothing changed there (a block placed against it, a
         * click the server undoes) or only a property changed (debug stick, a door opening). The same block with the
         * same entities keeps them: an entity whose offset or turn differs in the new state is moved there with
         * vanilla's teleport packet, the others get nothing. Only another block (broken, replaced) removes them.
         */
        private void blockChanged(BlockPos pos, BlockState state, Maps m, List<Packet<?>> after) {
            long chunk = ChunkKey(pos.getX() >> 4, pos.getZ() >> 4);
            Long2ObjectOpenHashMap<Shown> ids = shown.get(chunk);
            Shown old = ids == null ? null : ids.get(pos.asLong());
            Placed[] now = m.attach(Block.getId(state));
            if (old != null && now != null && old.block == state.getBlock() && sameEntities(old.parts, now)) {
                for (int i = 0; i < now.length; i++) {
                    Placed p = now[i];
                    if (p.x == old.parts[i].x && p.y == old.parts[i].y && p.z == old.parts[i].z && p.yaw == old.parts[i].yaw
                            && p.pitch == old.parts[i].pitch) continue;
                    after.add(ClientboundTeleportEntityPacket.teleport(old.ids[i], new PositionMoveRotation(new Vec3(pos.getX() + 0.5 + p.x,
                            pos.getY() + 0.5 + p.y, pos.getZ() + 0.5 + p.z), Vec3.ZERO, p.yaw, p.pitch), Set.of(), false));
                }
                ids.put(pos.asLong(), new Shown(old.ids, now, old.block));
                return;
            }
            if (old != null) {
                ids.remove(pos.asLong());
                told.remove(pos.asLong());
                after.add(new ClientboundRemoveEntitiesPacket(old.ids));
            }
            if (now != null) spawnAs(chunk, pos, state, m, after);
        }

        /** The same entities (count, type, name, data), wherever they are placed. */
        private static boolean sameEntities(Placed[] a, Placed[] b) {
            if (a.length != b.length) return false;
            for (int i = 0; i < a.length; i++) {
                if (a[i].type != b[i].type || !java.util.Objects.equals(a[i].name, b[i].name) || !a[i].data.equals(b[i].data)) return false;
            }
            return true;
        }

        /** Spawns the state's entities at the block: each at its offset from the center, turned with the block. */
        private void spawnAs(long chunk, BlockPos pos, BlockState state, Maps m, List<Packet<?>> after) {
            Placed[] parts = m.attach(Block.getId(state));
            int[] ids = new int[parts.length];
            for (int i = 0; i < parts.length; i++) {
                Placed p = parts[i];
                int id = ids[i] = IDS.getAndDecrement();
                after.add(new ClientboundAddEntityPacket(id, UUID.randomUUID(), pos.getX() + 0.5 + p.x, pos.getY() + 0.5 + p.y,
                        pos.getZ() + 0.5 + p.z, p.pitch, p.yaw, p.type, 0, Vec3.ZERO, p.yaw));
                if (!p.data.isEmpty()) after.add(new ClientboundSetEntityDataPacket(id, p.data));
            }
            told.remove(pos.asLong()); // shown anew: as register_block{ } gives it
            shown.computeIfAbsent(chunk, k -> new Long2ObjectOpenHashMap<>()).put(pos.asLong(), new Shown(ids, parts, state.getBlock()));
        }

        /** A named part at pos changed (modify_entity{ } on a block_part): its entity here gets every value (Netty's thread). */
        void partChanged(ChannelHandlerContext ctx, BlockPos pos, String name, BlockParts.Result r) {
            Long2ObjectOpenHashMap<Shown> at = shown.get(ChunkKey(pos.getX() >> 4, pos.getZ() >> 4));
            Shown s = at == null ? null : at.get(pos.asLong());
            boolean sent = false;
            if (s != null) {
                for (int i = 0; i < s.parts.length; i++) {
                    if (!name.equals(s.parts[i].name)) continue;
                    ctx.writeAndFlush(new ClientboundSetEntityDataPacket(s.ids[i], r.all()));
                    sent = true;
                }
            }
            // the game shows it: it has this now (again, if it was shown anew in between); else it never got it
            remember(pos, name, sent ? r.keep() : null);
        }
    }

    private static long ChunkKey(int x, int z) {
        return ((long) x << 32) | (z & 0xFFFFFFFFL);
    }

    // ---- chunk packets ------------------------------------------------------------------------------------------

    private static final Field CHUNK_BUFFER;

    static {
        try {
            CHUNK_BUFFER = ClientboundLevelChunkPacketData.class.getDeclaredField("buffer");
            CHUNK_BUFFER.setAccessible(true);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Lullaby bug: chunk packet layout changed on this version (" + e + ")", e);
        }
    }

    /** Buffers this hook made, with the positions of blocks with entities found in the original (weak: freed with their packets). */
    private static final Map<byte[], long[]> DONE = java.util.Collections.synchronizedMap(new java.util.WeakHashMap<>());
    private static final long[] NONE = new long[0];

    /**
     * Rewrites the sections of a chunk packet in place and gives back the positions of blocks that show an entity.
     * The packet may be shared by several players, so a rewritten buffer is remembered (with those positions) and
     * never rewritten twice. Section layout (LevelChunkSection.write): two shorts (block and fluid counts), the
     * block states, then the biomes; each is one byte of bits per entry, the palette (bits 0: one number; up to 8
     * for blocks / 3 for biomes: a count and that many numbers; more: none, the entries are the global numbers), then
     * the packed entries as longs.
     */
    private static long[] rewriteChunk(ClientboundLevelChunkPacketData data, Maps m, int minSectionY) {
        try {
            synchronized (data) {
                byte[] in = (byte[]) CHUNK_BUFFER.get(data);
                long[] known = DONE.get(in);
                if (known != null) return known;
                Scan s = scan(in, m);
                if (!s.changed && s.attach.length == 0) return NONE;
                byte[] out = s.changed ? rewriteSections(in, m.look) : in;
                long[] at = positions(in, s, m, minSectionY, data);
                DONE.put(out, at);
                if (out != in) CHUNK_BUFFER.set(data, out);
                return at;
            }
        } catch (IllegalAccessException e) {
            throw new IllegalStateException(e);
        }
    }

    private record Scan(boolean changed, int[] attach) {
    }

    /** Whether any state in the buffer changes, and which section indices hold a state with an entity. */
    private static Scan scan(byte[] in, Maps m) {
        Reader r = new Reader(in);
        boolean changed = false;
        List<Integer> withEntity = new ArrayList<>();
        int index = 0;
        while (r.p < in.length) {
            r.p += 4;
            int bits = r.u8();
            boolean ent = false;
            if (bits == 0) {
                int id = r.varInt();
                changed |= m.changes(id);
                ent |= m.attach(id) != null;
            } else if (bits <= 8) {
                int n = r.varInt();
                for (int i = 0; i < n; i++) {
                    int id = r.varInt();
                    changed |= m.changes(id);
                    ent |= m.attach(id) != null;
                }
                r.p += longs(4096, bits) * 8;
            } else {
                int count = longs(4096, bits), per = 64 / bits;
                long mask = (1L << bits) - 1;
                for (int i = 0; i < count; i++) {
                    long v = r.i64();
                    for (int j = 0; j < per; j++) {
                        int id = (int) ((v >>> (j * bits)) & mask);
                        changed |= m.changes(id);
                        ent |= m.attach(id) != null;
                    }
                }
            }
            r.skipBiomes();
            if (ent) withEntity.add(index);
            index++;
        }
        return new Scan(changed, withEntity.stream().mapToInt(Integer::intValue).toArray());
    }

    /** The packed positions of blocks with an entity, in the sections the scan found (decoded from the original buffer). */
    private static long[] positions(byte[] in, Scan s, Maps m, int minSectionY, ClientboundLevelChunkPacketData data) {
        if (s.attach.length == 0) return NONE;
        // The chunk's x and z aren't in the buffer; ClientHook passes them by reading the packet, so read them here
        // from the matching world chunk instead: the entries give positions inside the chunk (x, z 0..15).
        List<Long> out = new ArrayList<>();
        Reader r = new Reader(in);
        int index = 0, next = 0;
        while (r.p < in.length) {
            r.p += 4;
            int bits = r.u8();
            boolean want = next < s.attach.length && s.attach[next] == index;
            int[] palette = null;
            if (bits == 0) {
                int id = r.varInt();
                if (want) for (int i = 0; i < 4096; i++) out.add(local(index, minSectionY, i));
            } else if (bits <= 8) {
                int n = r.varInt();
                palette = new int[n];
                for (int i = 0; i < n; i++) palette[i] = r.varInt();
            }
            if (bits != 0) {
                int count = longs(4096, bits), per = 64 / bits;
                long mask = (1L << bits) - 1;
                int entry = 0;
                for (int i = 0; i < count; i++) {
                    long v = r.i64();
                    for (int j = 0; j < per && entry < 4096; j++, entry++) {
                        int e = (int) ((v >>> (j * bits)) & mask);
                        int id = palette != null ? (e < palette.length ? palette[e] : -1) : e;
                        if (want && m.attach(id) != null) out.add(local(index, minSectionY, entry));
                    }
                }
            }
            if (want) next++;
            r.skipBiomes();
            index++;
        }
        long[] arr = new long[out.size()];
        for (int i = 0; i < arr.length; i++) arr[i] = out.get(i);
        return arr;
    }

    /** A position inside the chunk (x, z 0..15, real y) packed as BlockPos; ClientHook adds the chunk's corner. */
    private static long local(int section, int minSectionY, int entry) {
        int x = entry & 15, z = (entry >> 4) & 15, y = entry >> 8;
        return BlockPos.asLong(x, (minSectionY + section) * 16 + y, z);
    }

    private static byte[] rewriteSections(byte[] in, int[] remap) {
        Reader r = new Reader(in);
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream(in.length + 64);
        while (r.p < in.length) {
            out.write(in, r.p, 4);
            r.p += 4;
            int bits = r.u8();
            out.write(bits);
            if (bits == 0) {
                writeVarInt(out, map(remap, r.varInt()));
            } else if (bits <= 8) {
                int n = r.varInt();
                writeVarInt(out, n);
                for (int i = 0; i < n; i++) writeVarInt(out, map(remap, r.varInt()));
                int len = longs(4096, bits) * 8;
                out.write(in, r.p, len);
                r.p += len;
            } else {
                int count = longs(4096, bits), per = 64 / bits;
                long mask = (1L << bits) - 1;
                for (int i = 0; i < count; i++) {
                    long v = r.i64(), nv = 0;
                    for (int j = 0; j < per; j++) {
                        long e = (v >>> (j * bits)) & mask;
                        nv |= ((long) map(remap, (int) e) & mask) << (j * bits);
                    }
                    for (int b = 7; b >= 0; b--) out.write((int) (nv >>> (b * 8)));
                }
            }
            int start = r.p;
            r.skipBiomes();
            out.write(in, start, r.p - start);
        }
        return out.toByteArray();
    }

    private static int map(int[] remap, int id) {
        return id >= 0 && id < remap.length ? remap[id] : id;
    }

    private static int longs(int entries, int bits) {
        int per = 64 / bits;
        return (entries + per - 1) / per;
    }

    private static void writeVarInt(java.io.ByteArrayOutputStream out, int v) {
        while ((v & ~0x7F) != 0) {
            out.write((v & 0x7F) | 0x80);
            v >>>= 7;
        }
        out.write(v);
    }

    /** Reads the section bytes (big-endian longs, var-ints as vanilla writes them). */
    private static final class Reader {
        final byte[] b;
        int p;

        Reader(byte[] b) {
            this.b = b;
        }

        int u8() {
            return b[p++] & 0xFF;
        }

        int varInt() {
            int v = 0, shift = 0, x;
            do {
                x = b[p++];
                v |= (x & 0x7F) << shift;
                shift += 7;
            } while ((x & 0x80) != 0);
            return v;
        }

        long i64() {
            long v = 0;
            for (int i = 0; i < 8; i++) v = (v << 8) | (b[p++] & 0xFF);
            return v;
        }

        void skipBiomes() {
            int bits = u8();
            if (bits == 0) {
                varInt();
            } else {
                if (bits <= 3) {
                    int n = varInt();
                    for (int i = 0; i < n; i++) varInt();
                }
                p += longs(64, bits) * 8;
            }
        }
    }
}
