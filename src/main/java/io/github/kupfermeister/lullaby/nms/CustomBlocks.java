package io.github.kupfermeister.lullaby.nms;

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
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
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
import net.minecraft.network.protocol.game.ClientboundLevelEventPacket;
import net.minecraft.network.protocol.game.ClientboundLevelParticlesPacket;
import net.minecraft.network.protocol.game.ClientboundRemoveEntitiesPacket;
import net.minecraft.network.protocol.game.ClientboundRespawnPacket;
import net.minecraft.network.protocol.game.ClientboundSectionBlocksUpdatePacket;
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
 * endermen's block) and spawns and removes the block entities' displays with the chunks. Break effects (level event
 * 2001) and the hit effects vanilla's server sends while someone mines (2019: particles, 2020: particles and hit
 * sound; 26.x sends these to everyone, the miner too) are rebuilt from the real block whenever its sounds or
 * particles differ from what the game would take from the appearance: the same sound, volume and pitch vanilla's
 * game plays, and the break particles at vanilla's positions and speeds (hit particles are a little bigger than
 * vanilla's: a particle packet can't set their size).</li>
 * <li><b>Mining.</b> The game works out mining speed and makes its own break effects from the block it is shown.
 * Where that differs from the real block (hardness, tool, sounds, particles) the game would be wrong, so with {@code
 * custom_hardness} on these blocks are mined by the server ({@link BreakSpeed}: the game's break speed is 0 while the
 * player looks at one, the server works out vanilla's progress and breaks it). With it off, a block whose
 * appearance mines differently is refused (red error) and shown as itself.</li>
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

    /** How a state's break and hit effects are rebuilt: particles of this state (null: none), this sound. */
    record Fx(BlockState particles, SoundType sound) {
    }

    /** An entity shown at each block of a state: its type and entity data (from a blueprint). */
    record Attach(EntityType<?> type, List<SynchedEntityData.DataValue<?>> data) {
    }

    /** What the hooks need, swapped whole. Arrays by vanilla's state number. */
    record Maps(int[] look, Fx[] fx, boolean[] serverMined, Attach[] attach) {
        boolean changes(int id) {
            return id >= 0 && id < look.length && look[id] != id;
        }

        Fx fx(int id) {
            return id >= 0 && id < fx.length ? fx[id] : null;
        }

        Attach attach(int id) {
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
    private static Map<Block, Attach> entities = new IdentityHashMap<>();
    private static volatile Maps maps;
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

    /** Whether the server mines this state (the game would mine or sound it differently). Any thread. */
    public static boolean serverMined(BlockState state) {
        Maps m = maps;
        int id = Block.getId(state);
        return m != null && id >= 0 && id < m.serverMined.length && m.serverMined[id];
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
        buildMaps(false);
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
        Map<Block, Attach> ents = new IdentityHashMap<>();
        Set<String> seen = new HashSet<>();
        boolean ledgerChanged = false;
        for (Decl d : decls) {
            try {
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
                    shown = a;
                }
                if (d.fields != null) {
                    Fields f = new Fields("register_block{}", d.fields);
                    Optional<BlockState> part = null;
                    if (f.has("particles")) {
                        Object v = f.raw("particles");
                        part = Boolean.FALSE.equals(v) ? Optional.empty()
                                : Optional.of(vanillaState(v instanceof String s ? s : String.valueOf(v), "particles"));
                    }
                    List<TagKey<Block>> t = null;
                    if (f.has("tags")) {
                        t = new ArrayList<>();
                        for (Object o : f.list("tags")) {
                            Identifier tid = o instanceof String s ? Identifier.tryParse(s.startsWith("#") ? s.substring(1) : s) : null;
                            if (tid == null) throw f.wrong("tags", "a list of block tag ids like { \"mineable/pickaxe\" }", o);
                            t.add(TagKey.create(Registries.BLOCK, tid));
                        }
                    }
                    Attach at = f.has("entity") ? attach(f.table("entity"), slots) : null;
                    BlockFields.apply(block, f); // checks every block field before writing any
                    List<String> known = new ArrayList<>(BlockFields.writableNames());
                    known.addAll(List.of("particles", "tags", "entity"));
                    f.only(known);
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
                if (showing != null && showing.getBlock() != block) look.put(block, showing);
            } catch (RuntimeException e) {
                problems.add(problem("error", d, "register_block{}: " + e.getMessage()));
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
        boolean changed = !look.equals(appearance) || !ents.equals(entities);
        appearance = look;
        particles = parts;
        tags = newTags;
        entities = ents;
        applyTags();
        buildMaps(customHardness);
        if (changed) resendChunks();
        return String.join("\n", problems);
    }

    /** The entity shown at each block: a blueprint's fields, made once into a vanilla entity to read its data. */
    private static Attach attach(Fields b, IntFunction<Object> slots) {
        String what = "register_block{}: entity";
        EntityType<?> type = Entities.type(b, what);
        ServerLevel level = MinecraftServer.getServer().overworld();
        Entity body = Entities.create(type, new Entities.Place(level, 0, 0, 0, 0, 0), what);
        for (Runnable change : Entities.prepare(b, body, slots, true, true)) change.run();
        b.done();
        List<SynchedEntityData.DataValue<?>> data = body.getEntityData().getNonDefaultValues();
        return new Attach(type, data == null ? List.of() : List.copyOf(data));
    }

    private static final String HARDNESS_OFF = ", so the game would mine it at another speed than the server."
            + " custom_hardness is off in the config: until it is on or the appearance mines the same,";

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

    private static String soundKey(SoundType s) {
        return s.getBreakSound().location() + " " + s.getHitSound().location() + " " + s.getStepSound().location() + " "
                + s.getPlaceSound().location() + " " + s.getFallSound().location() + " " + s.getVolume() + " " + s.getPitch();
    }

    /**
     * Rebuilds what the hooks read. For each state: the appearance number; Fx when its effects must be rebuilt (its
     * particles or sound differ from what the game takes from the appearance); whether the server mines it (with
     * custom_hardness on: the game would mine, sound or show it differently while mining); its entity.
     */
    private static void buildMaps(boolean customHardness) {
        int size = Block.BLOCK_STATE_REGISTRY.size();
        int[] look = new int[size];
        Fx[] fx = new Fx[size];
        boolean[] mined = new boolean[size];
        Attach[] attach = new Attach[size];
        for (int i = 0; i < size; i++) look[i] = i;
        Set<Block> blocks = new HashSet<>(appearance.keySet());
        blocks.addAll(particles.keySet());
        blocks.addAll(entities.keySet());
        blocks.addAll(BY_BLOCK.keySet());
        blocks.addAll(BlockFields.changedBlocks());
        for (Block b : blocks) {
            BlockState shownAs = appearance.get(b);
            Custom c = BY_BLOCK.get(b);
            Optional<BlockState> part = particles.get(b);
            Attach at = entities.get(b);
            for (BlockState s : b.getStateDefinition().getPossibleStates()) {
                int id = Block.getId(s);
                BlockState shown = shownAs != null ? shownAs : s;
                look[id] = Block.getId(shown);
                BlockState p = part != null ? part.orElse(null) : (c != null ? c.carrier : s);
                SoundType real = s.getSoundType(), client = (SoundType) BlockFields.original(shown, "sound");
                boolean effectsDiffer = p != shown || !soundKey(real).equals(soundKey(client));
                if (effectsDiffer) fx[id] = new Fx(p, real);
                mined[id] = customHardness && (effectsDiffer || mining(s, shown, null) != null);
                attach[id] = at;
            }
        }
        maps = new Maps(look, fx, mined, attach);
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
        if (maps == null) buildMaps(false);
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
            // closed in between
        }
    }

    /**
     * One per player; Netty's thread of that player only. Reads {@link #maps}; keeps the entity numbers it showed,
     * per chunk and block (packed positions), to remove them when the game forgets the chunk or the block changes.
     */
    private static final class ClientHook extends ChannelDuplexHandler {
        private final ServerPlayer player;
        private final Long2ObjectOpenHashMap<Long2IntOpenHashMap> shown = new Long2ObjectOpenHashMap<>();

        ClientHook(ServerPlayer player) {
            this.player = player;
        }

        @Override
        public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) throws Exception {
            Maps m = maps;
            if (m == null || !(msg instanceof Packet<?> p)) {
                super.write(ctx, msg, promise);
                return;
            }
            List<Packet<?>> after = new ArrayList<>(0);
            msg = rewrite(p, m, after);
            super.write(ctx, msg, promise);
            for (Packet<?> a : after) ctx.write(a);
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
                case ClientboundRespawnPacket r -> shown.clear(); // the game forgets all entities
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
                case ClientboundLevelEventPacket e when e.getType() == 2001 -> {
                    Fx fx = m.fx(e.getData());
                    if (fx != null) return bundle(breakEffects(e.getPos(), fx));
                    if (m.changes(e.getData())) return new ClientboundLevelEventPacket(2001, e.getPos(), look[e.getData()], e.isGlobalEvent());
                }
                case ClientboundLevelEventPacket e when e.getType() == 2019 || e.getType() == 2020 -> {
                    BlockState real = stateAt(e.getPos());
                    Fx fx = real == null ? null : m.fx(Block.getId(real));
                    if (fx != null) return bundle(hitEffects(e.getPos(), real, Direction.from3DDataValue(e.getData()), fx, e.getType() == 2020));
                }
                case ClientboundLevelParticlesPacket p when p.particle() instanceof BlockParticleOption b && m.changes(Block.getId(b.getState())) -> {
                    Fx fx = m.fx(Block.getId(b.getState()));
                    BlockState shownAs = fx != null ? fx.particles : Block.stateById(look[Block.getId(b.getState())]);
                    if (shownAs == null) return bundle(List.of());
                    return new ClientboundLevelParticlesPacket(new BlockParticleOption(b.getType(), shownAs), p.overrideLimiter(), p.alwaysShow(),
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
                        out.add(r);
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
            Attach a = real == null ? null : m.attach(Block.getId(real));
            if (a == null) return;
            int id = IDS.getAndDecrement();
            after.add(new ClientboundAddEntityPacket(id, UUID.randomUUID(), pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5, 0f, 0f,
                    a.type, 0, Vec3.ZERO, 0));
            if (!a.data.isEmpty()) after.add(new ClientboundSetEntityDataPacket(id, a.data));
            shown.computeIfAbsent(chunk, k -> new Long2IntOpenHashMap()).put(pos.asLong(), id);
        }

        private void removeChunk(long chunk, List<Packet<?>> after) {
            Long2IntOpenHashMap ids = shown.remove(chunk);
            if (ids != null && !ids.isEmpty()) after.add(new ClientboundRemoveEntitiesPacket(ids.values().toIntArray()));
        }

        private void blockChanged(BlockPos pos, BlockState state, Maps m, List<Packet<?>> after) {
            long chunk = ChunkKey(pos.getX() >> 4, pos.getZ() >> 4);
            Long2IntOpenHashMap ids = shown.get(chunk);
            if (ids != null && ids.containsKey(pos.asLong())) after.add(new ClientboundRemoveEntitiesPacket(ids.remove(pos.asLong())));
            if (m.attach(Block.getId(state)) != null && (ids == null || !ids.containsKey(pos.asLong()))) spawnAs(chunk, pos, state, m, after);
        }

        private void spawnAs(long chunk, BlockPos pos, BlockState state, Maps m, List<Packet<?>> after) {
            Attach a = m.attach(Block.getId(state));
            int id = IDS.getAndDecrement();
            after.add(new ClientboundAddEntityPacket(id, UUID.randomUUID(), pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5, 0f, 0f,
                    a.type, 0, Vec3.ZERO, 0));
            if (!a.data.isEmpty()) after.add(new ClientboundSetEntityDataPacket(id, a.data));
            shown.computeIfAbsent(chunk, k -> new Long2IntOpenHashMap()).put(pos.asLong(), id);
        }
    }

    private static long ChunkKey(int x, int z) {
        return ((long) x << 32) | (z & 0xFFFFFFFFL);
    }

    @SuppressWarnings("unchecked")
    private static Packet<?> bundle(List<Packet<?>> packets) {
        List<Packet<? super ClientGamePacketListener>> list = new ArrayList<>();
        for (Packet<?> p : packets) list.add((Packet<? super ClientGamePacketListener>) p);
        return new ClientboundBundlePacket(list);
    }

    // ---- effects, as vanilla's game makes them (its LevelEventHandler and ParticleEngine) ------------------------

    private static void sound(List<Packet<?>> out, SoundEvent e, BlockPos pos, float volume, float pitch) {
        if (e == SoundEvents.EMPTY) return;
        out.add(new ClientboundSoundPacket(BuiltInRegistries.SOUND_EVENT.wrapAsHolder(e), SoundSource.BLOCKS, pos.getX() + 0.5,
                pos.getY() + 0.5, pos.getZ() + 0.5, volume, pitch, ThreadLocalRandom.current().nextLong()));
    }

    /** Event 2001: the break sound ((volume + 1) / 2, pitch × 0.8) and the break particles of each box of the shape. */
    private static List<Packet<?>> breakEffects(BlockPos pos, Fx fx) {
        List<Packet<?>> out = new ArrayList<>();
        sound(out, fx.sound.getBreakSound(), pos, (fx.sound.getVolume() + 1f) / 2f, fx.sound.getPitch() * 0.8f);
        BlockState p = fx.particles;
        if (p == null || p.isAir()) return out;
        BlockParticleOption option = new BlockParticleOption(ParticleTypes.BLOCK, p);
        for (AABB box : p.getShape(EmptyBlockGetter.INSTANCE, pos).toAabbs()) {
            double dx = Math.min(1.0, box.maxX - box.minX), dy = Math.min(1.0, box.maxY - box.minY), dz = Math.min(1.0, box.maxZ - box.minZ);
            int nx = Math.max(2, (int) Math.ceil(dx / 0.25)), ny = Math.max(2, (int) Math.ceil(dy / 0.25)), nz = Math.max(2, (int) Math.ceil(dz / 0.25));
            for (int i = 0; i < nx; i++) for (int j = 0; j < ny; j++) for (int k = 0; k < nz; k++) {
                double fx0 = (i + 0.5) / nx, fy0 = (j + 0.5) / ny, fz0 = (k + 0.5) / nz;
                // count 0: the game uses the three distances as the particle's own speed
                out.add(new ClientboundLevelParticlesPacket(option, false, false, pos.getX() + fx0 * dx + box.minX, pos.getY() + fy0 * dy + box.minY,
                        pos.getZ() + fz0 * dz + box.minZ, (float) (fx0 - 0.5), (float) (fy0 - 0.5), (float) (fz0 - 0.5), 1f, 0));
            }
        }
        return out;
    }

    /** Events 2019/2020: one hit particle on the hit face, and for 2020 the hit sound ((volume + 1) / 8, pitch × 0.5). */
    private static List<Packet<?>> hitEffects(BlockPos pos, BlockState real, Direction face, Fx fx, boolean withSound) {
        List<Packet<?>> out = new ArrayList<>();
        if (withSound) sound(out, fx.sound.getHitSound(), pos, (fx.sound.getVolume() + 1f) / 8f, fx.sound.getPitch() * 0.5f);
        BlockState p = fx.particles;
        if (p == null || p.isAir()) return out;
        AABB b = real.getShape(EmptyBlockGetter.INSTANCE, pos).isEmpty() ? new AABB(0, 0, 0, 1, 1, 1) : real.getShape(EmptyBlockGetter.INSTANCE, pos).bounds();
        ThreadLocalRandom r = ThreadLocalRandom.current();
        double x = pos.getX() + r.nextDouble() * (b.maxX - b.minX - 0.2) + 0.1 + b.minX;
        double y = pos.getY() + r.nextDouble() * (b.maxY - b.minY - 0.2) + 0.1 + b.minY;
        double z = pos.getZ() + r.nextDouble() * (b.maxZ - b.minZ - 0.2) + 0.1 + b.minZ;
        switch (face) {
            case DOWN -> y = pos.getY() + b.minY - 0.1;
            case UP -> y = pos.getY() + b.maxY + 0.1;
            case NORTH -> z = pos.getZ() + b.minZ - 0.1;
            case SOUTH -> z = pos.getZ() + b.maxZ + 0.1;
            case WEST -> x = pos.getX() + b.minX - 0.1;
            case EAST -> x = pos.getX() + b.maxX + 0.1;
        }
        out.add(new ClientboundLevelParticlesPacket(new BlockParticleOption(ParticleTypes.BLOCK, p), false, false, x, y, z, 0f, 0f, 0f, 0f, 0));
        return out;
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
