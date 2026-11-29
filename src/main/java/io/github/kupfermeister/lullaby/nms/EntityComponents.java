package io.github.kupfermeister.lullaby.nms;

import io.github.kupfermeister.lullaby.lua.Wire;
import java.io.IOException;
import java.io.InputStream;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassModel;
import java.lang.classfile.CodeElement;
import java.lang.classfile.MethodModel;
import java.lang.classfile.Opcode;
import java.lang.classfile.instruction.ConstantInstruction;
import java.lang.classfile.instruction.FieldInstruction;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.IntFunction;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import net.minecraft.core.Holder;
import net.minecraft.core.component.DataComponentType;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.util.StringRepresentable;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.item.component.ResolvableProfile;

/**
 * Vanilla's entity components (jft 2026-11-29): the values an entity takes from a spawn egg and gives with
 * Entity.get, such as minecraft:wolf/variant, minecraft:cat/collar, minecraft:sheep/color or the mannequin's
 * minecraft:profile. Read and changed only through vanilla's own Entity.get and Entity.setComponent (which calls the
 * entity's own applyImplicitComponent), with each component's own codec.
 *
 * <p>Which entity takes which component is never typed: it is read from the server jar once, from the bytecode of
 * every entity class's applyImplicitComponent (the DataComponents constants it names; a class takes its own and its
 * superclasses'), and each component's id from DataComponents' static initializer (the id text loaded right before
 * the constant is stored). Both are read without running vanilla, so the docs build (tools/goals/GoalList.java) gets
 * the same list.
 *
 * <p>Fields: each component is also a plain entity field named after the part of its id behind the last "/"
 * (wolf/variant: variant, cat/collar: collar, profile: profile). A component whose name is already a field of
 * Entities.java (custom_name) stays only in entity.components, the hand field covers it. Two components of one class
 * with the same name are a Lullaby bug (startup stops). entity.components holds every component the entity takes,
 * by full id, in vanilla's codec shape (item_stack.components' shape).
 *
 * <p>Main thread only (entities); the catalog itself is read once and never changes.
 */
public final class EntityComponents {

    private static final String DATA_COMPONENTS = DataComponents.class.getName().replace('.', '/');

    /** Internal class name -> the DataComponents constants its own applyImplicitComponent names. */
    private static Map<String, Set<String>> ownOf;
    /** Internal class name -> its superclass's. */
    private static Map<String, String> superOf;
    /** DataComponents constant -> the component's id path ("wolf/variant"). */
    private static Map<String, String> idOf;
    /** Every field name a component gives, sorted (the field list's order after Entities.java's own). */
    private static List<String> names;
    private static Set<String> hand = Set.of();

    private static final Map<Class<?>, Map<String, DataComponentType<?>>> BY_CLASS = new IdentityHashMap<>();

    private EntityComponents() {
    }

    /** "wolf/variant" -> "variant"; "profile" -> "profile". */
    static String fieldName(String idPath) {
        return idPath.substring(idPath.lastIndexOf('/') + 1);
    }

    private static Path jarOf(Class<?> c) {
        try {
            URI uri = c.getProtectionDomain().getCodeSource().getLocation().toURI();
            return Path.of(uri);
        } catch (Exception e) {
            throw new IllegalStateException("Lullaby bug: can't find the server jar holding " + c.getName(), e);
        }
    }

    private static synchronized void catalog() {
        if (ownOf != null) return;
        Map<String, Set<String>> own = new HashMap<>();
        Map<String, String> sup = new HashMap<>();
        Map<String, String> ids = new HashMap<>();
        Path jar = jarOf(Entity.class);
        try (JarFile file = new JarFile(jar.toFile())) {
            for (var en = file.entries(); en.hasMoreElements(); ) {
                JarEntry e = en.nextElement();
                String n = e.getName();
                boolean entityClass = n.startsWith("net/minecraft/world/entity/") && n.endsWith(".class");
                if (!entityClass && !n.equals(DATA_COMPONENTS + ".class")) continue;
                ClassModel m;
                try (InputStream in = file.getInputStream(e)) {
                    m = ClassFile.of().parse(in.readAllBytes());
                }
                String self = m.thisClass().asInternalName();
                if (!entityClass) {
                    ids.putAll(componentIds(m));
                    continue;
                }
                m.superclass().ifPresent(s -> sup.put(self, s.asInternalName()));
                for (MethodModel method : m.methods()) {
                    if (!method.methodName().equalsString("applyImplicitComponent")) continue;
                    Set<String> named = new TreeSet<>();
                    method.code().ifPresent(code -> {
                        for (CodeElement el : code) {
                            if (el instanceof FieldInstruction f && f.opcode() == Opcode.GETSTATIC
                                    && f.owner().asInternalName().equals(DATA_COMPONENTS)) named.add(f.name().stringValue());
                        }
                    });
                    if (!named.isEmpty()) own.computeIfAbsent(self, k -> new TreeSet<>()).addAll(named);
                }
            }
        } catch (IOException e) {
            throw new IllegalStateException("Lullaby bug: can't read the server jar " + jar + " for the entity components: " + e.getMessage(), e);
        }
        TreeSet<String> all = new TreeSet<>();
        for (Set<String> s : own.values()) {
            for (String constant : s) {
                String id = ids.get(constant);
                if (id == null) throw new IllegalStateException("Lullaby bug: DataComponents." + constant + " has no id in its static initializer");
                String name = fieldName(id);
                if (!hand.contains(name)) all.add(name);
            }
        }
        superOf = sup;
        idOf = ids;
        names = List.copyOf(all);
        ownOf = own;
    }

    /** Each DataComponents constant's id: the last text loaded before the static initializer stores the constant. */
    private static Map<String, String> componentIds(ClassModel m) {
        Map<String, String> out = new HashMap<>();
        for (MethodModel method : m.methods()) {
            if (!method.methodName().equalsString("<clinit>")) continue;
            method.code().ifPresent(code -> {
                String last = null;
                for (CodeElement el : code) {
                    if (el instanceof ConstantInstruction c && c.constantValue() instanceof String s) last = s;
                    if (el instanceof FieldInstruction f && f.opcode() == Opcode.PUTSTATIC
                            && f.owner().asInternalName().equals(DATA_COMPONENTS) && last != null) {
                        out.put(f.name().stringValue(), last);
                        last = null;
                    }
                }
            });
        }
        return out;
    }

    /** Once at startup, before the first field list: the field names Entities.java owns itself. */
    static void handFields(Collection<String> names) {
        hand = Set.copyOf(names);
    }

    /** The field names components give, sorted. */
    static List<String> names() {
        catalog();
        return names;
    }

    /** The components an entity of this class takes, by field name (also custom_name), in id order. */
    static Map<String, DataComponentType<?>> of(Class<?> type) {
        catalog();
        synchronized (BY_CLASS) {
            Map<String, DataComponentType<?>> found = BY_CLASS.get(type);
            if (found != null) return found;
            TreeMap<String, DataComponentType<?>> byId = new TreeMap<>();
            // the real class chain: Lullaby's own subclasses (register_entity{ } hosts) aren't in the server jar
            for (Class<?> k = type; k != null; k = k.getSuperclass()) {
                String c = k.getName().replace('.', '/');
                for (String constant : ownOf.getOrDefault(c, Set.of())) {
                    try {
                        byId.put(idOf.get(constant), (DataComponentType<?>) DataComponents.class.getField(constant).get(null));
                    } catch (ReflectiveOperationException e) {
                        throw new IllegalStateException("Lullaby bug: no DataComponents." + constant, e);
                    }
                }
            }
            Map<String, DataComponentType<?>> out = new LinkedHashMap<>();
            for (Map.Entry<String, DataComponentType<?>> e : byId.entrySet()) {
                DataComponentType<?> before = out.put(fieldName(e.getKey()), e.getValue());
                // FORMAT: two components of one entity class with the same field name (a bug in Lullaby, not in a script)
                if (before != null) throw new IllegalStateException("Lullaby bug: " + type.getSimpleName()
                        + " takes two components named " + fieldName(e.getKey()) + "; Lullaby's field names need another rule");
            }
            found = Map.copyOf(out);
            BY_CLASS.put(type, found);
            return found;
        }
    }

    private static String id(DataComponentType<?> type) {
        return BuiltInRegistries.DATA_COMPONENT_TYPE.getKey(type).toString();
    }

    // ---- reading ----

    /** A value as ToLua takes it: a table goes as a tree, a plain value as it is. */
    private static Object lua(Object v) {
        return v instanceof Map || v instanceof List ? new Wire.Tree(v) : v == LuaOps.NONE || v == LuaOps.EMPTY_TABLE ? new Wire.Tree(new LinkedHashMap<>()) : v;
    }

    /** entity.<name>: the component's value, nil if this entity takes no component of that name. */
    @SuppressWarnings({"unchecked", "rawtypes"})
    static Object read(Entity e, String name) {
        DataComponentType type = of(e.getClass()).get(name);
        if (type == null) return null;
        Object value = e.get(type);
        if (value == null) return null;
        if (value instanceof ResolvableProfile p) return new Wire.Tree(Textures.profileOut(p));
        return lua(Codecs.componentOut(type, value));
    }

    /** entity.components: every component it takes, by full id, in vanilla's codec shape (nil values left out). */
    @SuppressWarnings({"unchecked", "rawtypes"})
    static Object readAll(Entity e) {
        Map<Object, Object> out = new LinkedHashMap<>();
        for (DataComponentType type : of(e.getClass()).values()) {
            Object value = e.get(type);
            if (value != null) out.put(id(type), Codecs.componentOut(type, value));
        }
        return new Wire.Tree(out);
    }

    // ---- changing ----

    /** The change for field {@code name} (a component field), or null if this entity takes no such component. */
    @SuppressWarnings({"unchecked", "rawtypes"})
    static Runnable prepare(Fields a, String name, Entity e, IntFunction<Object> slots) {
        DataComponentType type = of(e.getClass()).get(name);
        if (type == null) return null;
        Object value = value(a, name, type, e, a.raw(name), slots);
        return () -> e.setComponent(type, value);
    }

    /** components = { ["minecraft:wolf/variant"] = "pale", collar = "red", ... }: ids it doesn't take are ignored. */
    @SuppressWarnings({"unchecked", "rawtypes"})
    static Runnable prepareAll(Fields a, String f, Entity e, IntFunction<Object> slots) {
        Fields t = a.table(f);
        Map<String, DataComponentType<?>> takes = new HashMap<>();
        for (DataComponentType<?> type : of(e.getClass()).values()) takes.put(id(type), type);
        List<Runnable> sets = new ArrayList<>();
        for (Map.Entry<Object, Object> entry : t.entries().entrySet()) {
            Object key = entry.getKey();
            // FORMAT: components key that is no text
            if (!(key instanceof String k)) throw a.wrong(f, "a table with component ids as keys", key);
            String full = k.indexOf(':') < 0 ? "minecraft:" + k : k;
            Identifier id = Identifier.tryParse(full);
            // FORMAT: an unknown component id
            if (id == null || !BuiltInRegistries.DATA_COMPONENT_TYPE.containsKey(id))
                throw new IllegalArgumentException(a.what() + ": " + f + ": there is no component \"" + k + "\"");
            DataComponentType type = takes.get(id.toString());
            if (type == null) continue; // a component this entity doesn't take: ignored, like a field it doesn't have
            Object value = value(a, f + "[\"" + k + "\"]", type, e, entry.getValue(), slots);
            sets.add(() -> e.setComponent(type, value));
        }
        return () -> { for (Runnable s : sets) s.run(); };
    }

    /** The value from Lua: vanilla's codec, the profile through Textures, errors with the names vanilla knows. */
    @SuppressWarnings({"unchecked", "rawtypes"})
    private static Object value(Fields a, String field, DataComponentType type, Entity e, Object raw, IntFunction<Object> slots) {
        if (type == DataComponents.PROFILE && !field.startsWith("components")) return Textures.profileIn(a, field, raw, slots);
        try {
            return Codecs.componentIn(type, Codecs.plain(raw, slots));
        } catch (IllegalArgumentException ex) {
            List<String> known = choices(e.get(type));
            if (known != null) throw a.wrong(field, "one of " + String.join(", ", known), raw);
            // FORMAT: a component value vanilla's codec refuses
            throw new IllegalArgumentException(a.what() + ": " + field + ": " + ex.getMessage());
        }
    }

    /** The names a value of this sort can have (registry ids, or a fixed list's names); null if it isn't one. */
    private static List<String> choices(Object sample) {
        if (sample instanceof Holder<?> h && h.unwrapKey().isPresent()) {
            var key = h.unwrapKey().get().registryKey();
            var registry = MinecraftServer.getServer().registryAccess().lookup(key);
            if (registry.isEmpty()) return null;
            List<String> out = new ArrayList<>();
            for (var k : registry.get().listElementIds().toList()) out.add(Entities.shortId(k.identifier()));
            out.sort(null);
            return out;
        }
        if (sample instanceof Enum<?> en && sample instanceof StringRepresentable) {
            List<String> out = new ArrayList<>();
            for (Object c : en.getDeclaringClass().getEnumConstants()) out.add(((StringRepresentable) c).getSerializedName());
            return out;
        }
        return null;
    }

    // ---- the list for the docs (tools/goals/GoalList.java; read by tools/docs/Docs.java) ----

    /**
     * Writes one line per component field: component <TAB> field name <TAB> full id <TAB> entity ids that take it
     * <TAB> value sort (id, names:a,b,c, number, whole, boolean, text, profile, table). Reads no running server.
     */
    public static void writeList(Path out, String header) throws IOException {
        catalog();
        Map<String, Set<String>> takers = new TreeMap<>(); // full id -> entity type ids
        for (java.lang.reflect.Field f : net.minecraft.world.entity.EntityTypes.class.getFields()) {
            if (!(f.getGenericType() instanceof java.lang.reflect.ParameterizedType p) || f.getType() != EntityType.class) continue;
            if (!(p.getActualTypeArguments()[0] instanceof Class<?> c)) continue;
            String entityId = f.getName().toLowerCase(Locale.ROOT);
            for (String k = c.getName().replace('.', '/'); k != null; k = superOf.get(k)) {
                for (String constant : ownOf.getOrDefault(k, Set.of())) {
                    takers.computeIfAbsent(constant, x -> new TreeSet<>()).add(entityId);
                }
            }
        }
        List<String> lines = new ArrayList<>(header.lines().toList());
        TreeMap<String, String> rows = new TreeMap<>();
        for (Map.Entry<String, Set<String>> t : takers.entrySet()) {
            String id = idOf.get(t.getKey());
            String sort;
            try {
                sort = sortWord(DataComponents.class.getField(t.getKey()).getGenericType());
            } catch (NoSuchFieldException e) {
                throw new IllegalStateException("Lullaby bug: no DataComponents." + t.getKey(), e);
            }
            rows.put(fieldName(id) + "\t" + id, "component\t" + fieldName(id) + "\tminecraft:" + id + "\t"
                    + String.join(",", t.getValue()) + "\t" + sort);
        }
        lines.addAll(rows.values());
        Files.write(out, lines, java.nio.charset.StandardCharsets.UTF_8);
    }

    /** The value sort of DataComponentType<T> for the docs, from T alone (no vanilla code runs). */
    private static String sortWord(java.lang.reflect.Type t) {
        if (!(t instanceof java.lang.reflect.ParameterizedType p)) return "table";
        java.lang.reflect.Type v = p.getActualTypeArguments()[0];
        Class<?> raw = v instanceof java.lang.reflect.ParameterizedType q ? (Class<?>) q.getRawType() : v instanceof Class<?> c ? c : Object.class;
        if (raw == Holder.class) return "id";
        if (raw == Integer.class) return "whole";
        if (raw == Float.class || raw == Double.class) return "number";
        if (raw == Boolean.class) return "boolean";
        if (raw == ResolvableProfile.class) return "profile";
        if (net.minecraft.network.chat.Component.class.isAssignableFrom(raw)) return "text";
        if (raw.isEnum() && StringRepresentable.class.isAssignableFrom(raw)) {
            try {
                List<String> words = new ArrayList<>();
                for (Object c : raw.getEnumConstants()) words.add(((StringRepresentable) c).getSerializedName());
                return "names:" + String.join(",", words);
            } catch (LinkageError | RuntimeException e) {
                io.github.kupfermeister.lullaby.debug.SilentErrors.drop(e); // the enum needs vanilla running: no list
                return "name";
            }
        }
        return "table";
    }
}
