package io.github.kupfermeister.lullaby.nms;

import io.github.kupfermeister.lullaby.lua.Wire;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.IntFunction;
import net.minecraft.core.BlockPos;
import net.minecraft.core.GlobalPos;
import net.minecraft.core.UUIDUtil;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.Unit;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.Brain;
import net.minecraft.world.entity.ai.memory.ExpirableValue;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;

/**
 * entity.memories (jft 2026-11-29): the brain memories that are properties of the entity. The rule is vanilla's own:
 * a memory vanilla saves with the entity (MemoryModuleType.canSerialize, it has a codec) is a property (home,
 * job_site, angry_at, play_dead_ticks, ...); the others are what the brain works out by itself every few ticks
 * (nearest players, walk target, ...) and belong to the later AI actions. Only the memories the entity's brain has
 * are read or changed: vanilla throws when a brain is asked for one it doesn't have, so a memory the entity lacks is
 * left out on reading and ignored on changing.
 *
 * <p>Values go through each memory's own codec (vanilla's ExpirableValue: value plus ticks left). Lua sees them as
 * Lullaby values by the memory's value class (from MemoryModuleType's field types, never typed): GlobalPos a
 * global_pos, BlockPos a block_pos, UUID the entity if it is loaded (else its UUID text), Unit true, numbers and
 * booleans as they are. Main thread only.
 */
public final class Memories {

    /** Short name -> the memory, saved ones only, sorted. */
    private static Map<String, MemoryModuleType<?>> byName;
    /** Memory -> its value class (List for lists). */
    private static Map<MemoryModuleType<?>, Type> valueOf;

    private Memories() {
    }

    private static synchronized void catalog() {
        if (byName != null) return;
        Map<MemoryModuleType<?>, Type> values = new HashMap<>();
        for (java.lang.reflect.Field f : MemoryModuleType.class.getFields()) {
            if (f.getType() != MemoryModuleType.class || !(f.getGenericType() instanceof ParameterizedType p)) continue;
            try {
                values.put((MemoryModuleType<?>) f.get(null), p.getActualTypeArguments()[0]);
            } catch (IllegalAccessException e) {
                throw new IllegalStateException("Lullaby bug: can't read MemoryModuleType." + f.getName(), e);
            }
        }
        Map<String, MemoryModuleType<?>> names = new TreeMap<>();
        for (var type : BuiltInRegistries.MEMORY_MODULE_TYPE) {
            if (!type.canSerialize()) continue;
            names.put(Entities.shortId(BuiltInRegistries.MEMORY_MODULE_TYPE.getKey(type)), type);
        }
        valueOf = values;
        byName = names;
    }

    private static Class<?> raw(Type t) {
        if (t instanceof ParameterizedType p) return (Class<?>) p.getRawType();
        return t instanceof Class<?> c ? c : Object.class;
    }

    private static Type item(Type t) {
        return t instanceof ParameterizedType p ? p.getActualTypeArguments()[0] : Object.class;
    }

    // ---- reading ----

    /** entity.memories: { name = value | { value = , ticks_left = }, ... } for the saved memories it has a value in. */
    static Object read(Entity e) {
        if (!(e instanceof LivingEntity living)) return null;
        catalog();
        Map<Object, Object> out = new TreeMap<>((a, b) -> String.valueOf(a).compareTo(String.valueOf(b)));
        Brain<?> brain = living.getBrain();
        brain.forEach(new Brain.Visitor() {
            @Override
            public <U> void acceptEmpty(MemoryModuleType<U> type) {
            }

            @Override
            public <U> void accept(MemoryModuleType<U> type, U value) {
                if (type.canSerialize()) out.put(name(type), out(valueOf.get(type), value));
            }

            @Override
            public <U> void accept(MemoryModuleType<U> type, U value, long timeToLive) {
                if (!type.canSerialize()) return;
                Map<Object, Object> one = new LinkedHashMap<>();
                one.put("value", out(valueOf.get(type), value));
                one.put("ticks_left", (double) timeToLive);
                out.put(name(type), one);
            }
        });
        return new Wire.Tree(new LinkedHashMap<>(out));
    }

    private static String name(MemoryModuleType<?> type) {
        return Entities.shortId(BuiltInRegistries.MEMORY_MODULE_TYPE.getKey(type));
    }

    /** A memory value for Lua (markers become Lullaby values, see Codecs.treeOut). */
    private static Object out(Type t, Object v) {
        if (v instanceof GlobalPos g) {
            Map<Object, Object> m = new LinkedHashMap<>();
            m.put(Boolean.TRUE, "global_pos");
            m.put(1.0, g.dimension().identifier().toString());
            m.put(2.0, (double) g.pos().getX());
            m.put(3.0, (double) g.pos().getY());
            m.put(4.0, (double) g.pos().getZ());
            return m;
        }
        if (v instanceof BlockPos p) {
            Map<Object, Object> m = new LinkedHashMap<>();
            m.put(Boolean.TRUE, "block_pos");
            m.put(1.0, (double) p.getX());
            m.put(2.0, (double) p.getY());
            m.put(3.0, (double) p.getZ());
            return m;
        }
        if (v instanceof UUID uuid) {
            for (ServerLevel level : MinecraftServer.getServer().getAllLevels()) {
                Entity found = level.getEntities().get(uuid);
                if (found != null && !found.isRemoved()) return found; // Codecs.treeOut makes it the entity
            }
            return uuid.toString();
        }
        if (v instanceof Unit) return Boolean.TRUE;
        if (v instanceof Number n) return n.doubleValue();
        if (v instanceof Boolean) return v;
        if (v instanceof Iterable<?> list) {
            List<Object> l = new ArrayList<>();
            for (Object one : list) l.add(out(item(t), one));
            return l;
        }
        return String.valueOf(v); // a value sort vanilla adds later: its text until Lullaby knows it
    }

    // ---- changing ----

    /**
     * memories = { home = global_pos, angry_at = "uuid", is_panicking = true, play_dead_ticks = { value = 20,
     * ticks_left = 20 }, liked_player = false (forget it) }. The library sends entities as their UUID and locations
     * and blocks as global_pos.
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    static Runnable prepare(Fields a, String f, Entity e, IntFunction<Object> slots) {
        catalog();
        Fields t = a.table(f);
        if (!(e instanceof LivingEntity living)) {
            t.entries();
            return null;
        }
        Brain<?> brain = living.getBrain();
        List<Runnable> sets = new ArrayList<>();
        for (Map.Entry<Object, Object> entry : t.entries().entrySet()) {
            String key = String.valueOf(entry.getKey());
            String field = f + "." + key;
            MemoryModuleType type = byName.get(key.startsWith("minecraft:") ? key.substring(10) : key);
            if (type == null) {
                List<String> close = Fields.closeNames(key, byName.keySet());
                // FORMAT: a memory name vanilla doesn't save (or a typo), with close names
                throw new IllegalArgumentException(a.what() + ": " + field + ": no memory vanilla saves is called \"" + key + "\""
                        + (close.isEmpty() ? " (memories: " + String.join(", ", byName.keySet()) + ")" : " (did you mean " + String.join(", ", close) + "?)"));
            }
            Object raw = entry.getValue();
            if (Boolean.FALSE.equals(raw) && raw(valueOf.get(type)) != Boolean.class) {
                if (brain.checkMemory(type, net.minecraft.world.entity.ai.memory.MemoryStatus.REGISTERED)) sets.add(() -> brain.eraseMemory(type));
                continue;
            }
            Object value = raw;
            Object ticks = null;
            if (raw instanceof Wire.Table table && table.kind < 0 && table.hash.containsKey("value")) {
                Fields one = new Fields(a.what() + ": " + field, raw);
                value = one.raw("value");
                if (one.has("ticks_left")) ticks = (double) one.long64("ticks_left", 0);
                one.done();
            }
            Map<Object, Object> shape = new LinkedHashMap<>();
            shape.put("value", in(a, field, valueOf.get(type), Codecs.plain(value, slots)));
            if (ticks != null) shape.put("ttl", ticks);
            ExpirableValue parsed;
            try {
                com.mojang.serialization.Codec<Object> codec = (com.mojang.serialization.Codec<Object>) type.getCodec().orElseThrow();
                parsed = (ExpirableValue) codec.parse(Codecs.lua(), shape).getOrThrow(IllegalArgumentException::new);
            } catch (IllegalArgumentException ex) {
                // FORMAT: a memory value vanilla refuses
                throw new IllegalArgumentException(a.what() + ": " + field + ": " + ex.getMessage());
            }
            if (!brain.checkMemory(type, net.minecraft.world.entity.ai.memory.MemoryStatus.REGISTERED)) continue; // not this brain's
            Object v = parsed.value();
            if (parsed.timeToLive().isPresent()) {
                long ttl = (Long) parsed.timeToLive().get();
                sets.add(() -> brain.setMemoryWithExpiry(type, v, ttl));
            } else {
                sets.add(() -> brain.setMemory(type, v));
            }
        }
        return () -> { for (Runnable s : sets) s.run(); };
    }

    /** A Lua value in the codec shape of the memory's value class. */
    private static Object in(Fields a, String field, Type t, Object v) {
        Class<?> c = raw(t);
        if (c == UUID.class) {
            if (!(v instanceof String s)) throw a.wrong(field, "an entity, a player or a UUID text", v);
            UUID uuid;
            try {
                uuid = UUID.fromString(s);
            } catch (IllegalArgumentException e) {
                throw a.wrong(field, "an entity, a player or a UUID text", v);
            }
            List<Object> ints = new ArrayList<>();
            for (int i : UUIDUtil.uuidToIntArray(uuid)) ints.add((double) i);
            return ints;
        }
        if (c == Unit.class) {
            if (!Boolean.TRUE.equals(v)) throw a.wrong(field, "true (or false to forget it)", v);
            return LuaOps.EMPTY_TABLE;
        }
        if (List.class.isAssignableFrom(c) && v instanceof List<?> l) {
            List<Object> out = new ArrayList<>();
            for (Object one : l) out.add(in(a, field, item(t), one));
            return out;
        }
        return v;
    }

    /** The saved memory names, for the docs and errors. */
    static List<String> names() {
        catalog();
        return List.copyOf(byName.keySet());
    }
}
