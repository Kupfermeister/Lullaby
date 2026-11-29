package io.github.kupfermeister.lullaby.nms;

import io.github.kupfermeister.lullaby.lua.Wire;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.lang.reflect.TypeVariable;
import java.lang.reflect.WildcardType;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.IntFunction;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.ItemStackTemplate;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.material.Fluid;

/**
 * Owner of the item fields that are not components: what an item's Java class holds and {@code /give} can't set (the
 * block a BlockItem places, the fluid of a bucket, the entity of a boat, what crafting leaves, ...). item_type( )
 * reads them ({@link #read}), register_item{ } writes them ({@link #parse}, {@link #set}).
 *
 * <p>The catalog is never a typed list: it is every instance field of every item's class, from the class up to
 * {@link Item}, found by reflection over vanilla's item registry the first time it is asked for. Names are Mojang's
 * own field names in snake_case ({@code wallBlock} → {@code wall_block}), so they differ between classes where vanilla's
 * do ({@code BoatItem.entityType}, {@code MinecartItem.type}). Two rules leave fields out, never a name:
 * <ul>
 * <li>only {@code final} fields: a non-final one is the item's own working state (CrossbowItem's
 * {@code startSoundPlayed}), not a setting;</li>
 * <li>only fields of a kind Lullaby can hand to scripts ({@link Kind}): the others are listed by {@link #writeList}
 * (today: the registry holder and the feature flags of {@link Item}).</li>
 * </ul>
 *
 * <p>Writing changes vanilla's item object in place, so the server really works with the new value (a stone item with
 * block = dirt places dirt, through BlockItem's own code). The first change of an item keeps its original values
 * ({@link #ORIGINAL}): each script load first puts every changed item back ({@link #restoreAll}), then applies the
 * declarations again, so a removed field or declaration really goes back to vanilla. The players' games keep their
 * own copy of vanilla's items: what they predict (placing a block, a bucket's fluid) is vanilla's until the server's
 * answer arrives. Main thread only (it reads and writes live item objects).
 */
public final class ItemFields {

    private ItemFields() {
    }

    /** How a field's Java value becomes a script value and back. */
    enum Kind {
        BLOCK("a block id like \"stone\""), FLUID("a fluid id like \"water\""), ENTITY_TYPE("an entity id like \"cod\""),
        SOUND("a sound id like \"item.bucket.empty\" (also a resource pack's)"), TEXT("a text_component or text"),
        DIRECTION("a direction: down, up, north, south, west or east"),
        ITEM("an item_stack, an item_type, item text like \"bucket\" or false for nothing"),
        IDS("a list of ids like { \"minecraft:container/slot/ingot\" }"), WHOLE("a whole number"), NUMBER("a number"),
        BOOLEAN("true or false"), WORDS("text");

        final String need;

        Kind(String need) {
            this.need = need;
        }

        static Kind of(Type t) {
            Class<?> c = raw(t);
            if (c == null) return null;
            if (Block.class.isAssignableFrom(c)) return BLOCK;
            if (Fluid.class.isAssignableFrom(c)) return FLUID;
            if (c == EntityType.class) return ENTITY_TYPE;
            if (c == SoundEvent.class) return SOUND;
            if (Component.class.isAssignableFrom(c)) return TEXT;
            if (c == Direction.class) return DIRECTION;
            if (c == ItemStackTemplate.class) return ITEM;
            if (c == int.class || c == long.class) return WHOLE;
            if (c == float.class || c == double.class) return NUMBER;
            if (c == boolean.class) return BOOLEAN;
            if (c == String.class) return WORDS;
            if (List.class.isAssignableFrom(c) && t instanceof ParameterizedType p
                    && raw(p.getActualTypeArguments()[0]) == Identifier.class) return IDS;
            return null;
        }
    }

    /** One field of one class. */
    record Spec(String name, Field field, Kind kind) {
    }

    private static Map<Class<?>, List<Spec>> byClass; // each item class -> its fields, Item's own first
    private static Map<String, String> unreadable;    // "Class.field" -> the Java type Lullaby can't hand on
    /** Every changed item -> its fields' vanilla values (before Lullaby's first change). */
    private static final Map<Item, Map<Spec, Object>> ORIGINAL = new IdentityHashMap<>();

    private static Class<?> raw(Type t) {
        if (t instanceof Class<?> c) return c;
        if (t instanceof ParameterizedType p && p.getRawType() instanceof Class<?> c) return c;
        return null;
    }

    private static void catalog() {
        if (byClass != null) return;
        Map<Class<?>, List<Spec>> classes = new IdentityHashMap<>();
        Map<String, String> skipped = new TreeMap<>();
        for (Item item : BuiltInRegistries.ITEM) {
            Class<?> type = item.getClass();
            if (classes.containsKey(type)) continue;
            List<Class<?>> chain = new ArrayList<>();
            for (Class<?> c = type; c != null && Item.class.isAssignableFrom(c); c = c.getSuperclass()) chain.add(c);
            Collections.reverse(chain); // Item's fields first
            List<Spec> specs = new ArrayList<>();
            for (Class<?> c : chain) {
                for (Field f : c.getDeclaredFields()) {
                    int m = f.getModifiers();
                    if (Modifier.isStatic(m) || f.isSynthetic() || !Modifier.isFinal(m)) continue;
                    Kind kind = Kind.of(f.getGenericType());
                    if (kind == null) {
                        skipped.put(c.getSimpleName() + "." + f.getName(), f.getGenericType().getTypeName());
                        continue;
                    }
                    f.setAccessible(true);
                    specs.add(new Spec(Goals.snake(f.getName()), f, kind));
                }
            }
            classes.put(type, List.copyOf(specs));
        }
        byClass = classes;
        unreadable = Collections.unmodifiableMap(skipped);
    }

    /** This item's fields, in order (Item's own first). */
    static List<Spec> specs(Item item) {
        catalog();
        return byClass.getOrDefault(item.getClass(), List.of());
    }

    /** The field of this item by its script name, or null if its class has none by that name. */
    static Spec spec(Item item, String name) {
        for (Spec s : specs(item)) if (s.name.equals(name)) return s;
        return null;
    }

    /** The names of this item's fields, for errors. */
    static List<String> names(Item item) {
        List<String> names = new ArrayList<>();
        for (Spec s : specs(item)) names.add(s.name);
        return names;
    }

    private static Object get(Spec s, Item item) {
        try {
            return s.field.get(item);
        } catch (IllegalAccessException e) {
            throw new IllegalStateException("Lullaby bug: item field " + s.name + " can't be read", e);
        }
    }

    private static void put(Spec s, Item item, Object value) {
        try {
            s.field.set(item, value);
        } catch (IllegalAccessException e) {
            throw new IllegalStateException("Lullaby bug: item field " + s.name + " can't be written", e);
        }
    }

    /** The fields of this item, in order (Item's own first), as script values: ids as text, text as Component. */
    public static Map<String, Object> read(Item item) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (Spec s : specs(item)) out.put(s.name, value(s.kind, get(s, item)));
        return out;
    }

    private static Object value(Kind kind, Object v) {
        if (v == null) return null;
        return switch (kind) {
            case BLOCK -> BuiltInRegistries.BLOCK.getKey((Block) v).toString();
            case FLUID -> BuiltInRegistries.FLUID.getKey((Fluid) v).toString();
            case ENTITY_TYPE -> BuiltInRegistries.ENTITY_TYPE.getKey((EntityType<?>) v).toString();
            case SOUND -> ((SoundEvent) v).location().toString();
            case DIRECTION -> ((Direction) v).getSerializedName().toLowerCase(Locale.ROOT);
            case ITEM -> Codecs.itemText(((ItemStackTemplate) v).create());
            case IDS -> {
                List<String> ids = new ArrayList<>();
                for (Object id : (List<?>) v) ids.add(id.toString());
                yield ids;
            }
            default -> v; // TEXT (a Component, ToLua turns it), WHOLE, NUMBER, BOOLEAN, WORDS
        };
    }

    /**
     * A script's value for this field, checked, as the Java value the field holds. {@code a} is the declaration's
     * Fields (for the error wording); {@code v} the value as it came over the wire.
     */
    static Object parse(Spec s, Fields a, Object v, IntFunction<Object> slots) {
        String f = s.name;
        Class<?> type = s.field.getType();
        switch (s.kind) {
            case BLOCK -> {
                Identifier id = id(a, s, v);
                // FORMAT: register_item{ } names a block that doesn't exist
                return BuiltInRegistries.BLOCK.getOptional(id).orElseThrow(() -> new IllegalArgumentException(a.what() + ": " + f + ": there is no block \"" + v + "\""));
            }
            case FLUID -> {
                Identifier id = id(a, s, v);
                // FORMAT: register_item{ } names a fluid that doesn't exist
                return BuiltInRegistries.FLUID.getOptional(id).orElseThrow(() -> new IllegalArgumentException(a.what() + ": " + f + ": there is no fluid \"" + v + "\""));
            }
            case ENTITY_TYPE -> {
                Class<?> made = Goals.entityClass(a, f, v);
                for (Class<?> bound : entityBounds(s.field.getGenericType())) {
                    // FORMAT: an entity kind an item field can't take (a cow for a boat)
                    if (!bound.isAssignableFrom(made)) throw new IllegalArgumentException(a.what() + ": " + f + ": " + Fields.got(v)
                            + " isn't a " + Goals.snake(bound.getSimpleName()) + " (this field takes only those)");
                }
                return BuiltInRegistries.ENTITY_TYPE.getValue(id(a, s, v));
            }
            case SOUND -> {
                Identifier id = id(a, s, v);
                return BuiltInRegistries.SOUND_EVENT.getOptional(id).orElseGet(() -> SoundEvent.createVariableRangeEvent(id));
            }
            case TEXT -> {
                if (v instanceof String text) return Component.literal(text);
                return Codecs.componentFromTable(v, slots);
            }
            case DIRECTION -> {
                Direction d = v instanceof String text ? Direction.byName(text) : null;
                if (d == null) throw a.wrong(f, s.kind.need, v);
                return d;
            }
            case ITEM -> {
                if (Boolean.FALSE.equals(v)) return null;
                ItemStack stack;
                if (v instanceof String text) stack = Codecs.itemParse(text);
                else if (v instanceof Wire.Table t && Codecs.kindName(t.kind).equals("item_stack"))
                    stack = (ItemStack) slots.apply(((Number) t.hash.get(Boolean.TRUE)).intValue());
                else throw a.wrong(f, s.kind.need, v);
                return ItemStackTemplate.fromNonEmptyStack(stack);
            }
            case IDS -> {
                List<Identifier> ids = new ArrayList<>();
                for (Object o : a.list(v, f)) {
                    Identifier id = o instanceof String text ? Identifier.tryParse(text) : null;
                    if (id == null) throw a.wrong(f, s.kind.need, o);
                    ids.add(id);
                }
                return List.copyOf(ids);
            }
            case WHOLE -> {
                double d = a.number(v, f);
                if (d != Math.rint(d)) throw a.wrong(f, s.kind.need, v);
                return type == int.class ? (Object) (int) d : (Object) (long) d;
            }
            case NUMBER -> {
                double d = a.number(v, f);
                return type == float.class ? (Object) (float) d : (Object) d;
            }
            case BOOLEAN -> {
                if (v instanceof Boolean b) return b;
                throw a.wrong(f, s.kind.need, v);
            }
            default -> {
                if (v instanceof String text) return text;
                throw a.wrong(f, s.kind.need, v);
            }
        }
    }

    private static Identifier id(Fields a, Spec s, Object v) {
        Identifier id = v instanceof String text ? Identifier.tryParse(text) : null;
        if (id == null) throw a.wrong(s.name, s.kind.need, v);
        return id;
    }

    /** The entity classes an EntityType&lt;...&gt; field takes at most (a boat's: AbstractBoat), from its generic type. */
    private static List<Class<?>> entityBounds(Type t) {
        List<Class<?>> bounds = new ArrayList<>();
        if (!(t instanceof ParameterizedType p)) return bounds;
        Type arg = p.getActualTypeArguments()[0];
        Type[] up = arg instanceof WildcardType w ? w.getUpperBounds() : arg instanceof TypeVariable<?> v ? v.getBounds() : new Type[]{arg};
        for (Type b : up) {
            Class<?> c = raw(b);
            if (c != null && c != Object.class && c != Entity.class) bounds.add(c);
        }
        return bounds;
    }

    /** Writes a checked value (from {@link #parse}) into the item, keeping the vanilla value the first time. */
    static void set(Item item, Spec s, Object value) {
        ORIGINAL.computeIfAbsent(item, i -> new IdentityHashMap<>()).computeIfAbsent(s, sp -> get(sp, item));
        put(s, item, value);
    }

    /** Puts every changed item back to vanilla (at the start of each script load). */
    static void restoreAll() {
        ORIGINAL.forEach((item, fields) -> fields.forEach((s, v) -> put(s, item, v)));
        ORIGINAL.clear();
    }

    /** Every item class with its field names and kinds, one line each, for the docs and for checking by eye. */
    public static List<String> writeList() {
        catalog();
        Map<String, String> lines = new TreeMap<>();
        byClass.forEach((c, specs) -> {
            StringBuilder b = new StringBuilder();
            for (Spec s : specs) b.append(b.isEmpty() ? "" : ", ").append(s.name).append(':').append(s.kind.name().toLowerCase(Locale.ROOT));
            lines.put(c.getSimpleName(), c.getSimpleName() + " | " + b);
        });
        List<String> out = new ArrayList<>(lines.values());
        unreadable.forEach((f, t) -> out.add("can't be read yet: " + f + " (" + t + ")"));
        return out;
    }
}
