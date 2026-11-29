package io.github.kupfermeister.lullaby.nms;

import io.github.kupfermeister.lullaby.debug.SilentErrors;
import java.io.IOException;
import java.io.InputStream;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassModel;
import java.lang.classfile.MethodModel;
import java.lang.classfile.attribute.CodeAttribute;
import java.lang.classfile.attribute.LocalVariableInfo;
import java.lang.classfile.attribute.LocalVariableTableAttribute;
import java.lang.reflect.Constructor;
import java.lang.reflect.Modifier;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.lang.reflect.WildcardType;
import java.net.URI;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.StringJoiner;
import java.util.function.Predicate;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.tags.TagKey;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.ai.goal.Goal;
import net.minecraft.world.entity.ai.goal.GoalSelector;
import net.minecraft.world.entity.ai.goal.WrappedGoal;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;

/**
 * Vanilla's goals as data, for register_entity{ brain = }: the catalog of every goal class in the server jar (found by
 * reading the jar's class files, never by a typed list), their keys, the settings each constructor takes and each goal
 * has, and the edits of a mob's two goal lists (vanilla's goalSelector "goals" and targetSelector "target_goals").
 *
 * <p>Keys: "minecraft:" plus the class's simple name in snake case ({@code PanicGoal} → {@code minecraft:panic_goal},
 * {@code Zombie.ZombieAttackTurtleEggGoal} → {@code minecraft:zombie_attack_turtle_egg_goal}). Two classes with the
 * same simple name get their outer class's name in front. Two goals of one list with the same key are told apart by
 * the items their item test accepts (the test is tried on every item: {@code minecraft:tempt_goal (carrot, potato,
 * beetroot)}), else by their order ({@code #2}).
 *
 * <p>Setting names are vanilla's own: a constructor's parameter names (Minecraft 26.x ships them in the class files'
 * local variable tables; read with Java's own class-file reader, java.lang.classfile) and a goal's field names, both in
 * snake case ({@code speedModifier} → {@code speed_modifier}). Only kinds a script can write are offered: numbers,
 * booleans, an entity kind (a Class) and an item test (a Predicate of ItemStack, given as item ids or "#tags").
 *
 * <p>Main thread only. The catalog is read once, the first time a brain is edited (one pass over the jar's entity
 * classes; guess 100–400 ms, not measured).
 */
public final class Goals {

    private Goals() {
    }

    // ---- the catalog ----

    /** A goal class: its key and the constructors a script can call (the mob first, then the settings). */
    record GoalClass(String key, Class<? extends Goal> type, List<Ctor> ctors) {
    }

    /** One constructor: which parameter is the body, and the names and types of the others, in order. */
    record Ctor(Constructor<?> ctor, int body, List<String> names, List<Type> types) {
        String describe() {
            return names.isEmpty() ? "()" : "(" + String.join(", ", names) + ")";
        }
    }

    private static Map<String, GoalClass> byKey;
    private static Map<Class<?>, String> keyOf;

    private static void catalog() {
        if (byKey != null) return;
        Map<String, String> superOf = new HashMap<>(); // binary class name -> its superclass's
        Path jar = jarOf(Goal.class);
        try (JarFile file = new JarFile(jar.toFile())) {
            for (var en = file.entries(); en.hasMoreElements(); ) {
                JarEntry e = en.nextElement();
                String n = e.getName();
                if (!n.startsWith("net/minecraft/world/entity/") || !n.endsWith(".class")) continue;
                try (InputStream in = file.getInputStream(e)) {
                    ClassModel m = ClassFile.of().parse(in.readAllBytes());
                    m.superclass().ifPresent(s -> superOf.put(m.thisClass().asInternalName(), s.asInternalName()));
                }
            }
        } catch (IOException e) {
            throw new IllegalStateException("Lullaby bug: can't read the server jar " + jar + " for vanilla's goals: " + e.getMessage(), e);
        }
        String goal = Goal.class.getName().replace('.', '/');
        List<String> goals = new ArrayList<>();
        for (String c : superOf.keySet()) {
            for (String s = c; s != null; s = superOf.get(s)) {
                if (s.equals(goal)) {
                    if (!c.equals(goal)) goals.add(c);
                    break;
                }
            }
        }
        Map<String, List<String>> bySimple = new HashMap<>();
        for (String c : goals) bySimple.computeIfAbsent(simple(c), k -> new ArrayList<>()).add(c);
        byKey = new LinkedHashMap<>();
        keyOf = new HashMap<>();
        goals.sort(null);
        for (String c : goals) {
            Class<?> type;
            try {
                type = Class.forName(c.replace('/', '.'), false, Goal.class.getClassLoader());
            } catch (ClassNotFoundException | LinkageError e) {
                SilentErrors.drop(e);
                continue;
            }
            String name = bySimple.get(simple(c)).size() > 1 ? outerAndSimple(c) : simple(c);
            String key = "minecraft:" + snake(name);
            @SuppressWarnings("unchecked")
            Class<? extends Goal> goalType = (Class<? extends Goal>) type;
            keyOf.put(type, key);
            byKey.put(key, new GoalClass(key, goalType, ctors(goalType)));
        }
    }

    /** The jar a class came from (Paper's server jar). */
    private static Path jarOf(Class<?> c) {
        try {
            URI uri = c.getProtectionDomain().getCodeSource().getLocation().toURI();
            return Path.of(uri);
        } catch (Exception e) {
            throw new IllegalStateException("Lullaby bug: can't find the server jar holding " + c.getName(), e);
        }
    }

    private static String simple(String internal) {
        String s = internal.substring(internal.lastIndexOf('/') + 1);
        return s.substring(s.lastIndexOf('$') + 1);
    }

    private static String outerAndSimple(String internal) {
        return internal.substring(internal.lastIndexOf('/') + 1).replace('$', '_');
    }

    /** camelCase or CamelCase → snake_case ("speedModifier" → "speed_modifier", "PanicGoal" → "panic_goal"). */
    static String snake(String name) {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < name.length(); i++) {
            char ch = name.charAt(i);
            if (Character.isUpperCase(ch)) {
                if (i > 0 && name.charAt(i - 1) != '_') out.append('_');
                out.append(Character.toLowerCase(ch));
            } else {
                out.append(ch);
            }
        }
        return out.toString();
    }

    /**
     * The constructors a script can call: public ones whose first parameter takes an entity (the body) and whose other
     * parameters all have names in the class file. Inner classes that need an outer object are left out by that rule.
     */
    private static List<Ctor> ctors(Class<? extends Goal> type) {
        List<Ctor> out = new ArrayList<>();
        if (Modifier.isAbstract(type.getModifiers())) return out;
        Map<String, List<String>> names = parameterNames(type);
        for (Constructor<?> c : type.getConstructors()) {
            Class<?>[] params = c.getParameterTypes();
            if (params.length == 0 || !Entity.class.isAssignableFrom(params[0])) continue;
            List<String> all = names.get(descriptor(c));
            if (all == null || all.size() != params.length) continue;
            Type[] generic = c.getGenericParameterTypes();
            List<String> settings = new ArrayList<>();
            List<Type> types = new ArrayList<>();
            for (int i = 1; i < params.length; i++) {
                settings.add(snake(all.get(i)));
                types.add(generic.length == params.length ? generic[i] : params[i]);
            }
            out.add(new Ctor(c, 0, settings, types));
        }
        return out;
    }

    /** Each constructor's parameter names by its descriptor, from the class file's local variable table. */
    private static Map<String, List<String>> parameterNames(Class<?> type) {
        Map<String, List<String>> out = new HashMap<>();
        String resource = type.getName().replace('.', '/') + ".class";
        try (InputStream in = type.getClassLoader().getResourceAsStream(resource)) {
            if (in == null) return out;
            ClassModel m = ClassFile.of().parse(in.readAllBytes());
            for (MethodModel method : m.methods()) {
                if (!method.methodName().equalsString("<init>")) continue;
                int count = method.methodTypeSymbol().parameterCount();
                int[] slots = new int[count];
                int slot = 1;
                for (int i = 0; i < count; i++) {
                    slots[i] = slot;
                    String d = method.methodTypeSymbol().parameterType(i).descriptorString();
                    slot += d.equals("J") || d.equals("D") ? 2 : 1;
                }
                String[] found = new String[count];
                method.findAttribute(java.lang.classfile.Attributes.code()).ifPresent((CodeAttribute code) ->
                        code.findAttribute(java.lang.classfile.Attributes.localVariableTable()).ifPresent((LocalVariableTableAttribute t) -> {
                            for (LocalVariableInfo v : t.localVariables()) {
                                if (v.startPc() != 0) continue;
                                for (int i = 0; i < count; i++) if (slots[i] == v.slot()) found[i] = v.name().stringValue();
                            }
                        }));
                List<String> list = new ArrayList<>();
                for (String f : found) {
                    if (f == null) {
                        list = null;
                        break;
                    }
                    list.add(f);
                }
                if (list != null) out.put(method.methodTypeSymbol().descriptorString(), list);
            }
        } catch (IOException e) {
            SilentErrors.drop(e);
        }
        return out;
    }

    private static String descriptor(Constructor<?> c) {
        StringBuilder d = new StringBuilder("(");
        for (Class<?> p : c.getParameterTypes()) d.append(p.descriptorString());
        return d.append(")V").toString();
    }

    /** A goal's key ("minecraft:panic_goal"); a goal of a class the catalog doesn't know (a plugin's) by its class name. */
    static String key(Goal goal) {
        catalog();
        String k = keyOf.get(goal.getClass());
        return k != null ? k : goal.getClass().getName();
    }

    /** "panic_goal" or "minecraft:panic_goal" (with an optional " (items)" or " #2" after it) → the full key. */
    static String fullKey(String given) {
        int space = given.indexOf(' ');
        String head = space < 0 ? given : given.substring(0, space);
        return head.indexOf(':') < 0 ? "minecraft:" + given : given;
    }

    // ---- the goals of one list, with unique keys ----

    /** A list's goals by their unique key, in the list's order. */
    static LinkedHashMap<String, WrappedGoal> listed(GoalSelector selector) {
        List<WrappedGoal> goals = new ArrayList<>(selector.getAvailableGoals());
        Map<String, Integer> count = new HashMap<>();
        for (WrappedGoal w : goals) count.merge(key(w.getGoal()), 1, Integer::sum);
        LinkedHashMap<String, WrappedGoal> out = new LinkedHashMap<>();
        Map<String, Integer> seen = new HashMap<>();
        for (WrappedGoal w : goals) {
            String k = key(w.getGoal());
            if (count.get(k) > 1) {
                String items = itemsOf(w.getGoal());
                String withItems = items == null ? null : k + " (" + items + ")";
                if (withItems != null && !out.containsKey(withItems)) {
                    k = withItems;
                } else {
                    int n = seen.merge(k, 1, Integer::sum);
                    if (n > 1) k = k + " #" + n;
                }
            }
            out.put(k, w);
        }
        return out;
    }

    /** The items a goal's item test accepts ("carrot, potato"), tried on every item; null if it has no item test. */
    private static String itemsOf(Goal goal) {
        for (java.lang.reflect.Field f : fields(goal.getClass())) {
            if (!isItemTest(f.getGenericType())) continue;
            try {
                f.setAccessible(true);
                @SuppressWarnings("unchecked")
                Predicate<ItemStack> test = (Predicate<ItemStack>) f.get(goal);
                if (test == null) continue;
                StringJoiner out = new StringJoiner(", ");
                for (Item item : BuiltInRegistries.ITEM) {
                    if (test.test(new ItemStack(item))) out.add(Entities.shortId(BuiltInRegistries.ITEM.getKey(item)));
                }
                return out.toString();
            } catch (ReflectiveOperationException | RuntimeException e) {
                SilentErrors.drop(e);
            }
        }
        return null;
    }

    /** A goal class's own fields and those of its parents up to Goal (not Goal's flags). */
    private static List<java.lang.reflect.Field> fields(Class<?> type) {
        List<java.lang.reflect.Field> out = new ArrayList<>();
        for (Class<?> c = type; c != null && c != Goal.class && c != Object.class; c = c.getSuperclass()) {
            for (java.lang.reflect.Field f : c.getDeclaredFields()) if (!Modifier.isStatic(f.getModifiers())) out.add(f);
        }
        return out;
    }

    // ---- values a script can give ----

    private static boolean isItemTest(Type t) {
        return t instanceof ParameterizedType p && p.getRawType() == Predicate.class
                && p.getActualTypeArguments().length == 1 && p.getActualTypeArguments()[0] == ItemStack.class;
    }

    /** The entity class a Class&lt;? extends X&gt; parameter takes at most (X), or null if it isn't one. */
    private static Class<?> entityClassBound(Type t) {
        if (!(t instanceof ParameterizedType p) || p.getRawType() != Class.class) return null;
        Type arg = p.getActualTypeArguments()[0];
        Type bound = arg instanceof WildcardType w ? w.getUpperBounds()[0]
                : arg instanceof java.lang.reflect.TypeVariable<?> v ? v.getBounds()[0] : arg;
        Class<?> b = bound instanceof Class<?> c ? c : bound instanceof ParameterizedType bp ? (Class<?>) bp.getRawType() : null;
        return b != null && Entity.class.isAssignableFrom(b) ? b : null;
    }

    private static boolean writable(Type t) {
        Class<?> raw = t instanceof Class<?> c ? c : null;
        if (raw != null && (raw == double.class || raw == float.class || raw == int.class || raw == long.class
                || raw == boolean.class || raw == Double.class || raw == Float.class || raw == Integer.class
                || raw == Long.class || raw == Boolean.class)) return true;
        return isItemTest(t) || entityClassBound(t) != null;
    }

    /** What a kind of setting takes, for errors. */
    private static String need(Type t) {
        if (isItemTest(t)) return "an item id, a \"#tag\" or a list of them";
        if (entityClassBound(t) != null) return "an entity id like \"zombie\"";
        Class<?> c = (Class<?>) t;
        if (c == boolean.class || c == Boolean.class) return "true or false";
        if (c == int.class || c == Integer.class || c == long.class || c == Long.class) return "a whole number";
        return "a number";
    }

    private static final Map<EntityType<?>, Class<?>> ENTITY_CLASS = new HashMap<>();

    /** A wire value as the Java value a setting of type {@code t} takes; the error names {@code field}. */
    static Object value(Fields a, String field, Object v, Type t) {
        if (isItemTest(t)) return itemTest(a, field, v);
        Class<?> bound = entityClassBound(t);
        if (bound != null) {
            Class<?> c = entityClass(a, field, v);
            // FORMAT: an entity kind a goal setting can't take
            if (!bound.isAssignableFrom(c)) throw new IllegalArgumentException(a.what() + ": " + field + ": " + Fields.got(v)
                    + " isn't a " + snake(bound.getSimpleName()) + " (this setting takes only those)");
            return c;
        }
        Class<?> c = (Class<?>) t;
        if (c == boolean.class || c == Boolean.class) {
            if (v instanceof Boolean b) return b;
            throw a.wrong(field, "true or false", v);
        }
        double d = a.number(v, field);
        if (c == int.class || c == Integer.class || c == long.class || c == Long.class) {
            if (d != Math.rint(d)) throw a.wrong(field, "a whole number", v);
            return c == int.class || c == Integer.class ? (Object) (int) d : (Object) (long) d;
        }
        return c == float.class || c == Float.class ? (Object) (float) d : (Object) d;
    }

    private static Class<?> entityClass(Fields a, String field, Object v) {
        Identifier id = v instanceof String s ? Identifier.tryParse(s) : null;
        if (id == null) throw a.wrong(field, "an entity id like \"zombie\"", v);
        if (id.equals(Identifier.withDefaultNamespace("player"))) return net.minecraft.world.entity.player.Player.class;
        EntityType<?> type = BuiltInRegistries.ENTITY_TYPE.getOptional(id).orElse(null);
        // FORMAT: an entity id that doesn't exist (goal setting)
        if (type == null) throw new IllegalArgumentException(a.what() + ": " + field + ": there is no entity \"" + v + "\"");
        return ENTITY_CLASS.computeIfAbsent(type, t -> {
            Entity e = t.create(MinecraftServer.getServer().overworld(), EntitySpawnReason.LOAD);
            // FORMAT: an entity kind vanilla can't make (goal setting)
            if (e == null) throw new IllegalArgumentException(a.what() + ": " + field + ": a " + v + " can't be made");
            return e.getClass();
        });
    }

    /** Item ids and "#tags" (one text or a list) as an item test. */
    private static Predicate<ItemStack> itemTest(Fields a, String field, Object v) {
        List<Object> list = v instanceof String ? List.of(v) : a.list(v, field);
        Set<Item> items = new HashSet<>();
        List<TagKey<Item>> tags = new ArrayList<>();
        for (Object o : list) {
            if (!(o instanceof String s)) throw a.wrong(field, "an item id, a \"#tag\" or a list of them", o);
            if (s.startsWith("#")) {
                Identifier id = Identifier.tryParse(s.substring(1));
                if (id == null) throw a.wrong(field, "an item tag like \"#pig_food\"", o);
                tags.add(TagKey.create(Registries.ITEM, id));
            } else {
                Identifier id = Identifier.tryParse(s);
                Item item = id == null ? null : BuiltInRegistries.ITEM.getOptional(id).orElse(null);
                // FORMAT: an item id that doesn't exist (goal setting)
                if (item == null) throw new IllegalArgumentException(a.what() + ": " + field + ": there is no item \"" + s + "\"");
                items.add(item);
            }
        }
        return stack -> {
            if (items.contains(stack.getItem())) return true;
            for (TagKey<Item> tag : tags) if (stack.is(tag)) return true;
            return false;
        };
    }

    // ---- edits ----

    /** One goal to add: its constructor, priority and settings (body left out, given when it is made). */
    record Add(String key, int priority, Ctor ctor, Object[] settings) {
    }

    /** One goal's changes: a new priority (or -1) and new field values by field. */
    record Change(String key, int priority, Map<java.lang.reflect.Field, Object> values) {
    }

    /** The edits of one goal list: removed keys, changes, then additions, in that order. */
    record ListEdit(List<String> remove, List<Change> change, List<Add> add) {
        static final ListEdit NONE = new ListEdit(List.of(), List.of(), List.of());
    }

    /**
     * Reads "goals = { [key] = false | { priority = , settings ... } }" (or target_goals) and checks it against
     * {@code body}, a throwaway of the brain's base with every earlier edit applied. One map, one rule (jft
     * 2026-11-29): a key the base has is changed (false: removed), a key it hasn't is added; "#2" after a key the base
     * has once adds a second one. Settings must fit. Changes nothing.
     */
    static ListEdit read(Fields list, GoalSelector selector, Mob body) {
        catalog();
        LinkedHashMap<String, WrappedGoal> have = listed(selector);
        List<String> remove = new ArrayList<>();
        List<Change> change = new ArrayList<>();
        List<Add> add = new ArrayList<>();
        for (Map.Entry<Object, Object> e : new ArrayList<>(list.entries().entrySet())) {
            // FORMAT: a goals key that is no text
            if (!(e.getKey() instanceof String s)) throw new IllegalArgumentException(list.what() + ": keys are goal keys like "
                    + "[\"minecraft:panic_goal\"], got " + Fields.got(e.getKey()));
            String k = fullKey(s);
            WrappedGoal w = have.get(k);
            Object v = e.getValue();
            if (Boolean.FALSE.equals(v)) {
                if (w == null) throw noGoal(list.what() + ": " + s + " = false", s, have.keySet());
                remove.add(k);
                list.has(s);
                continue;
            }
            Fields g = list.table(s);
            if (g == null) throw list.wrong(s, "false (remove it) or a table { priority = , settings ... }", v);
            if (w != null) change.add(readChange(g, k, w));
            else add.add(readAdd(g, s, k, have.keySet(), body));
        }
        list.done();
        return new ListEdit(remove, change, add);
    }

    /** The fields of a goal class a script can change, by setting name. */
    private static Map<String, java.lang.reflect.Field> settable(Class<?> type) {
        Map<String, java.lang.reflect.Field> out = new LinkedHashMap<>();
        for (java.lang.reflect.Field f : fields(type)) {
            if (writable(f.getGenericType())) out.putIfAbsent(snake(f.getName()), f);
        }
        return out;
    }

    private static Change readChange(Fields g, String k, WrappedGoal w) {
        int priority = g.has("priority") ? g.whole("priority", 0) : -1;
        Map<String, java.lang.reflect.Field> settable = settable(w.getGoal().getClass());
        Map<java.lang.reflect.Field, Object> values = new LinkedHashMap<>();
        for (Map.Entry<String, java.lang.reflect.Field> f : settable.entrySet()) {
            if (!g.has(f.getKey())) continue;
            values.put(f.getValue(), value(g, f.getKey(), g.raw(f.getKey()), f.getValue().getGenericType()));
        }
        List<String> takes = new ArrayList<>(settable.keySet());
        takes.add("priority");
        g.only(takes);
        return new Change(k, priority, values);
    }

    /** A key the brain doesn't have: a new goal. given is the key as written, k its full form. */
    private static Add readAdd(Fields g, String given, String k, Set<String> have, Mob body) {
        // "minecraft:tempt_goal #2": a second one of a goal the brain has; "(items)" only names goals that exist
        String head = k.replaceFirst(" #\\d+$", "");
        GoalClass gc = head.indexOf(' ') < 0 ? byKey.get(head) : null;
        // FORMAT: a goals key that is neither the brain's nor a vanilla goal
        if (gc == null) {
            List<String> close = Fields.closeNames(head, byKey.keySet());
            throw new IllegalArgumentException(g.what() + ": this brain has no goal \"" + given + "\" (it has "
                    + (have.isEmpty() ? "none" : Fields.names(have)) + ") and there is no vanilla goal of that name to add"
                    + (close.isEmpty() ? "" : " (close: " + Fields.names(close) + ")"));
        }
        int priority = g.whole("priority", 0);
        Set<String> given_ = new HashSet<>();
        for (Object key : g.entries().keySet()) if (key instanceof String s && !s.equals("priority")) given_.add(s);
        Ctor chosen = null;
        for (Ctor c : gc.ctors()) {
            if (new HashSet<>(c.names()).equals(given_) && c.types().stream().allMatch(Goals::writable)) {
                chosen = c;
                break;
            }
        }
        if (chosen == null) {
            StringJoiner ways = new StringJoiner(", ");
            for (Ctor c : gc.ctors()) if (c.types().stream().allMatch(Goals::writable)) ways.add(c.describe());
            // FORMAT: add with settings that fit none of the goal's constructors
            throw new IllegalArgumentException(g.what() + ": " + head + " takes " + (ways.length() == 0
                    ? "no settings a script can give (it needs values only Java has)"
                    : "these settings, exactly one way: " + ways) + "; got (" + String.join(", ", given_) + ")");
        }
        Class<?> bodyType = chosen.ctor().getParameterTypes()[0];
        // FORMAT: a goal that needs another kind of body than the brain has
        if (!bodyType.isInstance(body)) throw new IllegalArgumentException(g.what() + ": " + head + " needs a "
                + snake(bodyType.getSimpleName()) + " body, and this brain's body is a " + EntityType.getKey(body.getType()).getPath());
        Object[] settings = new Object[chosen.names().size()];
        for (int i = 0; i < settings.length; i++) {
            String name = chosen.names().get(i);
            settings[i] = value(g, name, g.raw(name), chosen.types().get(i));
        }
        g.has("priority");
        g.done();
        return new Add(head, priority, chosen, settings);
    }

    private static IllegalArgumentException noGoal(String what, String given, Set<String> have) {
        // FORMAT: removing (= false) a goal the brain doesn't have
        return new IllegalArgumentException(what + ": this brain has no goal \"" + given + "\" (it has "
                + (have.isEmpty() ? "none" : Fields.names(have)) + ")");
    }

    /** Applies one list's edits to a mob's goal list (checked before by {@link #read} on a body of the same kind). */
    static void apply(GoalSelector selector, ListEdit edit, Mob body) {
        LinkedHashMap<String, WrappedGoal> have = listed(selector);
        for (String k : edit.remove()) {
            WrappedGoal w = have.get(k);
            if (w != null) selector.removeGoal(w.getGoal());
        }
        for (Change c : edit.change()) {
            WrappedGoal w = have.get(c.key());
            if (w == null) continue;
            Goal goal = w.getGoal();
            for (Map.Entry<java.lang.reflect.Field, Object> v : c.values().entrySet()) {
                try {
                    v.getKey().setAccessible(true);
                    v.getKey().set(goal, v.getValue());
                } catch (ReflectiveOperationException e) {
                    throw new IllegalStateException("Lullaby bug: can't write " + v.getKey() + ": " + e.getMessage(), e);
                }
            }
            if (c.priority() >= 0 && c.priority() != w.getPriority()) {
                selector.removeGoal(goal);
                selector.addGoal(c.priority(), goal);
            }
        }
        for (Add a : edit.add()) {
            Object[] args = new Object[a.settings().length + 1];
            args[0] = body;
            System.arraycopy(a.settings(), 0, args, 1, a.settings().length);
            try {
                selector.addGoal(a.priority(), (Goal) a.ctor().ctor().newInstance(args));
            } catch (ReflectiveOperationException e) {
                Throwable cause = e.getCause() != null ? e.getCause() : e;
                // FORMAT: vanilla's goal constructor failed
                throw new IllegalArgumentException("register_entity{}: " + a.key() + " couldn't be made: " + cause.getMessage(), cause);
            }
        }
    }

    // ---- the list for the docs ----

    /** A setting's kind as one short word for goals.txt: number, whole, boolean, items, entity:<class>. */
    private static String kindWord(Type t) {
        if (isItemTest(t)) return "items";
        Class<?> bound = entityClassBound(t);
        if (bound != null) return "entity:" + snake(bound.getSimpleName());
        Class<?> c = (Class<?>) t;
        if (c == boolean.class || c == Boolean.class) return "boolean";
        if (c == int.class || c == Integer.class || c == long.class || c == Long.class) return "whole";
        return "number";
    }

    /**
     * Writes goals.txt (read by tools/docs/Docs.java): every goal of the catalog with the ways to add it and the
     * settings to change, then vanilla's path types for the motor's pathfinding_malus with their default cost. Run at
     * build by tools/goals/GoalList.java with the server's classes; no server runs, so only class files are read.
     */
    public static void writeList(Path out, String header) throws IOException {
        catalog();
        List<String> lines = new ArrayList<>(header.lines().toList());
        for (GoalClass gc : byKey.values()) {
            List<String> ways = new ArrayList<>();
            Set<String> bodies = new java.util.TreeSet<>();
            for (Ctor c : gc.ctors()) {
                if (!c.types().stream().allMatch(Goals::writable)) continue;
                StringJoiner w = new StringJoiner(",");
                for (int i = 0; i < c.names().size(); i++) w.add(c.names().get(i) + "=" + kindWord(c.types().get(i)));
                ways.add(w.toString());
                bodies.add(snake(c.ctor().getParameterTypes()[0].getSimpleName()));
            }
            StringJoiner change = new StringJoiner(",");
            for (Map.Entry<String, java.lang.reflect.Field> f : settable(gc.type()).entrySet()) {
                change.add(f.getKey() + "=" + kindWord(f.getValue().getGenericType()));
            }
            lines.add("goal\t" + gc.key() + "\t" + (bodies.isEmpty() ? "-" : String.join(",", bodies)) + "\t" + gc.type().getName());
            for (String w : ways) lines.add("\tadd\t" + w);
            lines.add("\tchange\t" + change);
        }
        for (net.minecraft.world.level.pathfinder.PathType p : net.minecraft.world.level.pathfinder.PathType.values()) {
            lines.add("path\t" + p.name().toLowerCase(Locale.ROOT) + "\t" + p.getMalus());
        }
        java.nio.file.Files.write(out, lines, java.nio.charset.StandardCharsets.UTF_8);
    }

    /** Every goal key of the catalog (for the docs' copy guide later and for errors). */
    static Set<String> allKeys() {
        catalog();
        return byKey.keySet();
    }

    /** "minecraft:panic_goal (speed_modifier)" lines: what each list of a mob holds now, for errors. */
    static String describe(GoalSelector selector) {
        return String.join(", ", listed(selector).keySet()).toLowerCase(Locale.ROOT);
    }
}
