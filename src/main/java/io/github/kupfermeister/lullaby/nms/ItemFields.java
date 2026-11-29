package io.github.kupfermeister.lullaby.nms;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStackTemplate;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.material.Fluid;

/**
 * The item fields that are not components: what an item's Java class holds and {@code /give} can't set (the block a
 * BlockItem places, the fluid of a bucket, the entity of a boat, what crafting leaves, ...). Planned owner of the
 * item fields scripts read and register_item{ } writes; so far only the catalog and reading (nothing calls it yet).
 *
 * <p>The catalog is never a typed list: it is every instance field of every item's class, from the class up to
 * {@link Item}, found by reflection over vanilla's item registry the first time it is asked for. Names are Mojang's
 * own field names in snake_case ({@code wallBlock} → {@code wall_block}), so they differ between classes where vanilla's
 * do ({@code BoatItem.entityType}, {@code MinecartItem.type}). Two rules leave fields out, never a name:
 * <ul>
 * <li>only {@code final} fields: a non-final one is the item's own working state (CrossbowItem's
 * {@code startSoundPlayed}), not a setting;</li>
 * <li>only fields of a kind Lullaby can hand to scripts ({@link Kind}): the others are listed by {@link #unreadable}
 * so the docs can say so (today: the registry holder and the feature flags of {@link Item}).</li>
 * </ul>
 * Main thread only (it reads live item objects).
 */
public final class ItemFields {

    private ItemFields() {
    }

    /** How a field's Java value becomes a script value. */
    enum Kind {
        BLOCK, FLUID, ENTITY_TYPE, SOUND, TEXT, DIRECTION, ITEM, IDS, WHOLE, NUMBER, BOOLEAN, WORDS;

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

    private static Map<Class<?>, List<Spec>> byClass; // each item class -> its fields, its own last
    private static Map<String, String> unreadable;    // "Class.field" -> the Java type Lullaby can't hand on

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

    /** The fields of this item, in order (Item's own first), as script values: ids as text, text as Component. */
    public static Map<String, Object> read(Item item) {
        catalog();
        Map<String, Object> out = new LinkedHashMap<>();
        for (Spec s : byClass.getOrDefault(item.getClass(), List.of())) {
            Object v;
            try {
                v = s.field.get(item);
            } catch (IllegalAccessException e) {
                throw new IllegalStateException("Lullaby bug: item field " + s.name + " can't be read", e);
            }
            out.put(s.name, value(s.kind, v));
        }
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
