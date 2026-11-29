package io.github.kupfermeister.lullaby.nms;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.IntFunction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.tags.TagKey;
import net.minecraft.world.item.Item;

/**
 * {@code register_item{ }}: changes to items, declared while scripts load and applied all at once at the end
 * ({@link #declare}), so a removed declaration is seen as removed: every changed item first goes back to vanilla
 * ({@link ItemFields#restoreAll}).
 *
 * <p>So far: vanilla items ({@code "stone"}), item tags ({@code "#minecraft:boats"}) and every item ({@code "*"}), with
 * the fields of their Java class ({@link ItemFields}: block, content, type, crafting_remaining_item, ...). These are
 * server-side only, so the players' games need nothing. Planned (not built): default components, tags, an appearance,
 * new items ({@code lullaby:...}) with a carrier and a ledger like blocks.txt.
 *
 * <p>Groups first, so a more exact declaration wins over them: "*", then "#tag" (file order), then single items. A
 * group sets a field on each of its items that has it; a field none of them has is an error. Main thread only.
 */
public final class CustomItems {

    private CustomItems() {
    }

    private record Decl(String id, String file, String line, Object fields) {
    }

    private static final List<Decl> PENDING = new ArrayList<>();

    public static void addDecl(String id, String file, String line, Object fields) {
        PENDING.add(new Decl(id, file, line, fields));
    }

    /**
     * All register_item{ } of this load at once. Gives back the problems, one per line: "error TAB file TAB line TAB
     * message" (CustomBlocks' format, reported by the library at the declaration's line).
     */
    public static String declare(IntFunction<Object> slots) {
        List<Decl> decls = new ArrayList<>(PENDING);
        PENDING.clear();
        ItemFields.restoreAll();
        List<String> problems = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        decls.sort(Comparator.comparingInt(d -> d.id.equals("*") ? 0 : d.id.startsWith("#") ? 1 : 2));
        for (Decl d : decls) {
            try {
                apply(d, seen, slots);
            } catch (IllegalArgumentException e) {
                problems.add("error\t" + d.file + "\t" + d.line + "\t" + e.getMessage().replace('\n', ' '));
            }
        }
        return String.join("\n", problems);
    }

    private static void apply(Decl d, Set<String> seen, IntFunction<Object> slots) {
        Fields a = d.fields == null ? null : new Fields("register_item{}", d.fields);
        List<Item> items = new ArrayList<>();
        String name;
        if (d.id.equals("*")) {
            name = "*";
            for (Item item : BuiltInRegistries.ITEM) items.add(item);
        } else if (d.id.startsWith("#")) {
            Identifier tag = Identifier.tryParse(d.id.substring(1));
            // FORMAT: register_item{ } id is not a tag
            if (tag == null) throw new IllegalArgumentException("register_item{}: id " + d.id + " is no item tag");
            name = "#" + tag;
            var set = BuiltInRegistries.ITEM.get(TagKey.create(Registries.ITEM, tag));
            // FORMAT: register_item{ } names an item tag that doesn't exist
            if (set.isEmpty()) throw new IllegalArgumentException("register_item{}: there is no item tag " + name);
            set.get().forEach(h -> items.add(h.value()));
        } else {
            Identifier key = Identifier.tryParse(d.id);
            Item item = key == null ? null : BuiltInRegistries.ITEM.getOptional(key).orElse(null);
            if (item == null) {
                // FORMAT: register_item{ } id that is neither a vanilla item nor a group (new items come later)
                if (key != null && !key.getNamespace().equals("minecraft"))
                    throw new IllegalArgumentException("register_item{}: new items (" + d.id + ") can't be declared yet: so far it changes vanilla items, \"#tags\" and \"*\"");
                throw new IllegalArgumentException("register_item{}: there is no item " + d.id);
            }
            name = key.toString();
            items.add(item);
        }
        // FORMAT: the same item or group declared twice
        if (!seen.add(name)) throw new IllegalArgumentException("register_item{}: " + name + " is declared twice");
        if (a == null) return;
        boolean group = items.size() != 1 || d.id.equals("*") || d.id.startsWith("#");
        // Check every value against every item first, so a bad one changes nothing.
        List<Runnable> writes = new ArrayList<>();
        for (Map.Entry<Object, Object> e : a.entries().entrySet()) {
            if (!(e.getKey() instanceof String field)) continue; // Fields.done() below refuses it
            boolean any = false;
            // One parse per Java field: items sharing it get the same value (and the same check of its kind).
            Map<java.lang.reflect.Field, Object> parsed = new java.util.HashMap<>();
            for (Item item : items) {
                ItemFields.Spec s = ItemFields.spec(item, field);
                if (s == null) continue;
                any = true;
                Object value = parsed.computeIfAbsent(s.field(), jf -> ItemFields.parse(s, a, a.raw(field), slots));
                writes.add(() -> ItemFields.set(item, s, value));
            }
            if (!any) {
                // FORMAT: register_item{ } field the item (or no item of the group) has
                throw new IllegalArgumentException(group
                        ? "register_item{}: no item of " + name + " has the field " + field
                        : "register_item{}: " + name + " has no field " + field + " (it has " + String.join(", ", ItemFields.names(items.get(0))) + ")");
            }
            a.raw(field);
        }
        a.done();
        writes.forEach(Runnable::run);
    }
}
