package io.github.kupfermeister.lullaby.nms;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.StringJoiner;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.tags.TagKey;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.SoundType;
import net.minecraft.world.level.block.state.BlockBehaviour;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.NoteBlockInstrument;
import net.minecraft.world.level.material.MapColor;
import net.minecraft.world.level.material.PushReaction;
import net.minecraft.world.level.storage.loot.LootTable;

/**
 * Owner of the block fields scripts read (block_state fields) and write (register_block{ } fields): each is one of
 * vanilla's own settings of a block, written straight into vanilla's field, so the server really works with it
 * (hardness in mining, friction in movement, the loot table in drops, ...). Some are per block (vanilla's
 * BlockBehaviour), some per state (BlockStateBase; register_block{ } sets them on every state of the block).
 *
 * <p>Vanilla blocks are changed in place, so the first change of a block keeps its original values ({@link #original}):
 * each script load first puts every changed block back ({@link #restoreAll}) and then applies the declarations again,
 * so a removed field or declaration really goes back to vanilla. The original values are also what the players'
 * games know (their own copy of vanilla), which {@link CustomBlocks} compares with to find blocks the game would mine
 * or sound differently.
 *
 * <p>Writable fields (names, owned here): {@link #WRITABLE}. Readable: those plus {@link #READ_ONLY}. The library reads
 * the names at startup; a startup check refuses a field name that is also a vanilla block property's name
 * ({@link #checkNames}), since block_state fields and properties share one namespace (s.hardness, s.facing).
 */
public final class BlockFields {

    private BlockFields() {
    }

    /** One setting: how to read it as text for Lua, check a script's value, and write it. */
    private abstract static class Spec {
        final String name, kind; // kind: Lua's reading kind, n (number) b (boolean) t (text) s (sound table) l (list)
        final String need;

        Spec(String name, String kind, String need) {
            this.name = name;
            this.kind = kind;
            this.need = need;
        }

        abstract Object get(BlockState s);

        /** The script's value, checked, as what {@link #set} takes. */
        abstract Object parse(Fields a);

        abstract void set(Block b, Object value);

        abstract String text(Object v);
    }

    private static Field field(Class<?> c, String name) {
        try {
            Field f = c.getDeclaredField(name);
            f.setAccessible(true);
            return f;
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Lullaby bug: block field " + name + " is gone on this version", e);
        }
    }

    private static Object read(Field f, Object o) {
        try {
            return f.get(o);
        } catch (IllegalAccessException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void write(Field f, Object o, Object v) {
        try {
            f.set(o, v);
        } catch (IllegalAccessException e) {
            throw new IllegalStateException(e);
        }
    }

    /** A per-block setting (vanilla's BlockBehaviour field). */
    private static class BlockSpec extends Spec {
        final Field f;
        final java.util.function.Function<Fields, Object> parser;
        final java.util.function.Function<Object, String> texter;

        BlockSpec(String name, String javaName, String kind, String need, java.util.function.Function<Fields, Object> parser,
                java.util.function.Function<Object, String> texter) {
            this(name, javaName, kind, need, parser, texter, BlockBehaviour.class);
        }

        BlockSpec(String name, String javaName, String kind, String need, java.util.function.Function<Fields, Object> parser,
                java.util.function.Function<Object, String> texter, Class<?> owner) {
            super(name, kind, need);
            this.f = field(owner, javaName);
            this.parser = parser;
            this.texter = texter;
        }

        Object get(BlockState s) {
            return read(f, s.getBlock());
        }

        Object parse(Fields a) {
            return parser.apply(a);
        }

        void set(Block b, Object v) {
            write(f, b, v);
        }

        String text(Object v) {
            return texter.apply(v);
        }
    }

    /** A per-state setting (vanilla's BlockStateBase field), written on every state of the block. */
    private static class StateSpec extends BlockSpec {
        StateSpec(String name, String javaName, String kind, String need, java.util.function.Function<Fields, Object> parser,
                java.util.function.Function<Object, String> texter) {
            super(name, javaName, kind, need, parser, texter, BlockBehaviour.BlockStateBase.class);
        }

        @Override
        Object get(BlockState s) {
            return read(f, s);
        }

        @Override
        void set(Block b, Object v) {
            for (BlockState s : b.getStateDefinition().getPossibleStates()) write(f, s, v);
        }
    }

    /** A float as its shortest text (0.2, not 0.20000000298 from widening it to a double). */
    static String floatText(float f) {
        return Codecs.numberText(Double.parseDouble(Float.toString(f)));
    }

    private static String num(Object v) {
        // a float prints as its shortest text (0.2, not 0.20000000298 from widening it to a double)
        return v instanceof Float f ? Codecs.numberText(Double.parseDouble(Float.toString(f))) : Codecs.numberText(((Number) v).doubleValue());
    }

    private static float number(Fields a, String key, double min) {
        double d = a.number(key, Double.NaN);
        if (!(d >= min) || Double.isInfinite(d)) throw a.wrong(key, "a number from " + Codecs.numberText(min) + " up", a.raw(key));
        return (float) d;
    }

    private static final Map<String, PushReaction> PUSH = new LinkedHashMap<>();
    private static final Map<String, NoteBlockInstrument> INSTRUMENT = new LinkedHashMap<>();

    static {
        for (PushReaction p : PushReaction.values()) PUSH.put(p.name().toLowerCase(Locale.ROOT), p);
        for (NoteBlockInstrument i : NoteBlockInstrument.values()) INSTRUMENT.put(i.getSerializedName(), i);
    }

    /** Every field register_block{ } writes, in the order the docs list them. */
    static final List<Spec> WRITABLE = new ArrayList<>();
    private static final Map<String, Spec> BY_NAME = new LinkedHashMap<>();

    private static void add(Spec s) {
        WRITABLE.add(s);
        BY_NAME.put(s.name, s);
    }

    static {
        add(new StateSpec("hardness", "destroySpeed", "n", "a number: 0 breaks at once, -1 never", a -> {
            float h = number(a, "hardness", -1);
            if (h < 0 && h != -1) throw a.wrong("hardness", "0 or more, or -1 (never breaks)", a.raw("hardness"));
            return h;
        }, BlockFields::num));
        add(new BlockSpec("explosion_resistance", "explosionResistance", "n", "a number from 0 up", a -> number(a, "explosion_resistance", 0), BlockFields::num));
        add(new BlockSpec("friction", "friction", "n", "a number from 0 up (vanilla 0.6, ice 0.98)", a -> number(a, "friction", 0), BlockFields::num));
        add(new BlockSpec("speed_factor", "speedFactor", "n", "a number from 0 up (vanilla 1, soul sand 0.4)", a -> number(a, "speed_factor", 0), BlockFields::num));
        add(new BlockSpec("jump_factor", "jumpFactor", "n", "a number from 0 up (vanilla 1, honey 0.5)", a -> number(a, "jump_factor", 0), BlockFields::num));
        add(new StateSpec("light", "lightEmission", "n", "a whole number from 0 to 15", a -> a.whole("light", 0, 0, 15), BlockFields::num));
        add(new StateSpec("requires_tool", "requiresCorrectToolForDrops", "b", "true or false", a -> a.bool("requires_tool", false), String::valueOf));
        add(new StateSpec("replaceable", "replaceable", "b", "true or false", a -> a.bool("replaceable", false), String::valueOf));
        add(new StateSpec("ignited_by_lava", "ignitedByLava", "b", "true or false", a -> a.bool("ignited_by_lava", false), String::valueOf));
        add(new StateSpec("push_reaction", "pushReaction", "t", "one of " + Fields.names(PUSH), a -> a.choice("push_reaction", PUSH, null),
                v -> ((PushReaction) v).name().toLowerCase(Locale.ROOT)));
        add(new StateSpec("note_instrument", "instrument", "t", "one of " + Fields.names(INSTRUMENT), a -> a.choice("note_instrument", INSTRUMENT, null),
                v -> ((NoteBlockInstrument) v).getSerializedName()));
        add(new StateSpec("map_color", "mapColor", "n", "a whole number from 0 to 63 (vanilla's map color ids)", a -> MapColor.byId(a.whole("map_color", 0, 0, 63)),
                v -> String.valueOf(((MapColor) v).id)));
        add(new BlockSpec("loot", "drops", "t", "a loot table id like \"minecraft:blocks/stone\", or false (drops nothing)", a -> {
            Object v = a.raw("loot");
            if (Boolean.FALSE.equals(v)) return Optional.empty();
            Identifier id = v instanceof String s ? Identifier.tryParse(s) : null;
            if (id == null) throw a.wrong("loot", "a loot table id like \"minecraft:blocks/stone\", or false", v);
            return Optional.of(ResourceKey.create(Registries.LOOT_TABLE, id));
        }, v -> ((Optional<?>) v).map(k -> ((ResourceKey<?>) k).identifier().toString()).orElse("")));
        add(new BlockSpec("sound", "soundType", "s", "a block id (its sounds), false (silent) or { break, step, place, hit, fall, volume, pitch }",
                BlockFields::parseSound, BlockFields::soundText));
    }

    /** Readable only: what vanilla works out itself (shape, block entity, ...). name → reader. */
    static final Map<String, java.util.function.Function<BlockState, String>> READ_ONLY = new LinkedHashMap<>();
    static final Map<String, String> READ_ONLY_KIND = new LinkedHashMap<>();

    private static void ro(String name, String kind, java.util.function.Function<BlockState, String> r) {
        READ_ONLY.put(name, r);
        READ_ONLY_KIND.put(name, kind);
    }

    static {
        ro("air", "b", s -> String.valueOf(s.isAir()));
        ro("block_entity", "b", s -> String.valueOf(s.hasBlockEntity()));
        ro("random_ticks", "b", s -> String.valueOf(s.isRandomlyTicking()));
        ro("solid", "b", s -> String.valueOf(s.isSolid()));
        ro("occludes", "b", s -> String.valueOf(s.canOcclude()));
        ro("full_block", "b", s -> String.valueOf(s.isCollisionShapeFullBlock(EmptyBlockGetter.INSTANCE, BlockPos.ZERO)));
        ro("collision", "b", s -> String.valueOf(!s.getCollisionShape(EmptyBlockGetter.INSTANCE, BlockPos.ZERO).isEmpty()));
        ro("tags", "l", s -> {
            StringJoiner j = new StringJoiner("\u001f");
            s.getBlock().builtInRegistryHolder().tags().forEach(t -> j.add(t.location().toString()));
            return j.toString();
        });
    }

    // ---- sounds ----

    private static SoundEvent sound(Fields t, String key, SoundEvent missing) {
        Object v = t.raw(key);
        if (v == null) return missing;
        if (Boolean.FALSE.equals(v)) return SoundEvents.EMPTY;
        Identifier id = v instanceof String s ? Identifier.tryParse(s) : null;
        if (id == null) throw t.wrong(key, "a sound id like \"block.stone.break\" (also a resource pack's), or false", v);
        return BuiltInRegistries.SOUND_EVENT.getOptional(id).orElseGet(() -> SoundEvent.createVariableRangeEvent(id));
    }

    private static Object parseSound(Fields a) {
        Object v = a.raw("sound");
        if (Boolean.FALSE.equals(v)) return SoundType.EMPTY;
        if (v instanceof String s) {
            Identifier id = Identifier.tryParse(s);
            Block b = id == null ? null : BuiltInRegistries.BLOCK.getOptional(id).orElse(null);
            if (b == null) throw a.wrong("sound", "a block id (whose sounds it gets), false or a table", v);
            return original(b.defaultBlockState(), "sound");
        }
        Fields t = a.table("sound");
        if (t == null) throw a.wrong("sound", "a block id, false or { break, step, place, hit, fall, volume, pitch }", v);
        SoundType base = SoundType.STONE;
        SoundType out = new SoundType((float) t.number("volume", base.getVolume()), (float) t.number("pitch", base.getPitch()),
                sound(t, "break", base.getBreakSound()), sound(t, "step", base.getStepSound()), sound(t, "place", base.getPlaceSound()),
                sound(t, "hit", base.getHitSound()), sound(t, "fall", base.getFallSound()));
        t.done();
        return out;
    }

    private static String soundText(Object v) {
        SoundType s = (SoundType) v;
        return String.join("\u001f", s.getBreakSound().location().toString(), s.getStepSound().location().toString(),
                s.getPlaceSound().location().toString(), s.getHitSound().location().toString(), s.getFallSound().location().toString(),
                Codecs.numberText(s.getVolume()), Codecs.numberText(s.getPitch()));
    }

    // ---- originals, applying, restoring ----

    /** A changed block's values before Lullaby touched it: per field, per state (block fields: index 0). */
    private record Original(Map<String, Object[]> values, List<TagKey<Block>> tags) {
    }

    private static final Map<Block, Original> ORIGINALS = new IdentityHashMap<>();

    /** Keeps a block's values before its first change (new blocks: their carrier copies). */
    static void remember(Block b) {
        if (ORIGINALS.containsKey(b)) return;
        List<BlockState> states = b.getStateDefinition().getPossibleStates();
        Map<String, Object[]> values = new LinkedHashMap<>();
        for (Spec s : WRITABLE) {
            Object[] v = new Object[s instanceof StateSpec ? states.size() : 1];
            for (int i = 0; i < v.length; i++) v[i] = s.get(states.get(i));
            values.put(s.name, v);
        }
        List<TagKey<Block>> tags;
        try {
            tags = b.builtInRegistryHolder().tags().toList();
        } catch (RuntimeException notBound) {
            tags = List.of();
        }
        ORIGINALS.put(b, new Original(values, tags));
    }

    /** What the players' games know of this state's field: the value before Lullaby changed it. */
    static Object original(BlockState s, String field) {
        Original o = ORIGINALS.get(s.getBlock());
        Spec spec = BY_NAME.get(field);
        if (o == null) return spec.get(s);
        Object[] v = o.values.get(field);
        return v.length == 1 ? v[0] : v[s.getBlock().getStateDefinition().getPossibleStates().indexOf(s)];
    }

    static List<TagKey<Block>> originalTags(Block b) {
        Original o = ORIGINALS.get(b);
        return o == null ? b.builtInRegistryHolder().tags().toList() : o.tags;
    }

    /** Puts every changed block back to its original values (each script load starts here). */
    static void restoreAll() {
        for (Block b : ORIGINALS.keySet()) restore(b);
    }

    /** Puts one block back to its original values (nothing if Lullaby never changed it). */
    static void restore(Block b) {
        Original o = ORIGINALS.get(b);
        if (o == null) return;
        List<BlockState> states = b.getStateDefinition().getPossibleStates();
        for (Spec s : WRITABLE) {
            Object[] v = o.values.get(s.name);
            if (s instanceof StateSpec ss) {
                for (int i = 0; i < states.size(); i++) write(ss.f, states.get(i), v[i]);
            } else {
                s.set(b, v[0]);
            }
        }
    }

    /** Blocks Lullaby has changed at some point this run (their values may be back to the originals). */
    static java.util.Set<Block> changedBlocks() {
        return ORIGINALS.keySet();
    }

    /** register_block{ }'s field names that are block fields (the rest are Lullaby's own: id, carrier, ...). */
    static boolean isField(String name) {
        return BY_NAME.containsKey(name);
    }

    /** Checks and writes the given fields on the block. Throws (naming the field) before writing anything. */
    static void apply(Block b, Fields a) {
        List<Object[]> todo = new ArrayList<>();
        for (Spec s : WRITABLE) if (a.has(s.name)) todo.add(new Object[] {s, s.parse(a)});
        remember(b);
        for (Object[] t : todo) ((Spec) t[0]).set(b, t[1]);
    }

    /** Writes one field's value (as vanilla keeps it: a Float for hardness, ...) on the block, remembering the original first. */
    static void set(Block b, String field, Object value) {
        remember(b);
        BY_NAME.get(field).set(b, value);
    }

    /** All fields of a state for block_state: lines "name TAB kind TAB value". */
    public static String readAll(BlockState s) {
        StringJoiner out = new StringJoiner("\n");
        for (Spec spec : WRITABLE) out.add(spec.name + "\t" + spec.kind + "\t" + spec.text(spec.get(s)));
        for (Map.Entry<String, java.util.function.Function<BlockState, String>> e : READ_ONLY.entrySet()) {
            out.add(e.getKey() + "\t" + READ_ONLY_KIND.get(e.getKey()) + "\t" + e.getValue().apply(s));
        }
        return out.toString();
    }

    /** Names register_block{ } writes. */
    public static List<String> writableNames() {
        return new ArrayList<>(BY_NAME.keySet());
    }

    /** Names only read. */
    public static List<String> readOnlyNames() {
        return new ArrayList<>(READ_ONLY.keySet());
    }

    /** Field names (for the library and the startup check). */
    public static List<String> names() {
        List<String> out = new ArrayList<>(BY_NAME.keySet());
        out.addAll(READ_ONLY.keySet());
        return out;
    }

    /**
     * Startup check: no field name may also be a property name of any vanilla block (they share block_state's
     * namespace) nor one of block_state's own keys. A clash stops loading with a "Lullaby bug" message.
     */
    public static void checkNames() {
        java.util.Set<String> props = new java.util.HashSet<>(List.of("type", "string", "with"));
        for (Block b : BuiltInRegistries.BLOCK) for (var p : b.getStateDefinition().getProperties()) props.add(p.getName());
        for (String n : names()) {
            if (props.contains(n)) throw new IllegalStateException("Lullaby bug: block field " + n + " is also a block property's name");
        }
    }

    static Holder<Block> holder(Block b) {
        return b.builtInRegistryHolder();
    }
}
