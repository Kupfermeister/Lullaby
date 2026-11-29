package io.github.kupfermeister.lullaby.nms;

import io.github.kupfermeister.lullaby.lua.Wire;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.IntFunction;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundGameEventPacket;
import net.minecraft.network.protocol.game.ClientboundPlayerAbilitiesPacket;
import net.minecraft.network.protocol.game.ClientboundPlayerInfoUpdatePacket;
import net.minecraft.network.protocol.game.ClientboundSetEntityDataPacket;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.effect.MobEffect;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.attributes.Attribute;
import net.minecraft.world.entity.ai.attributes.AttributeModifier;
import net.minecraft.world.entity.player.Abilities;
import net.minecraft.world.level.GameType;
import org.bukkit.event.entity.EntityPotionEffectEvent;

/**
 * Entity actions beside modify_entity{ } (jft 2026-11-29): add_effect{ }, clear_effect{ }, the attributes field and
 * clientside_modify_entity{ }. Main thread only.
 */
public final class EntityActions {

    private EntityActions() {
    }

    private static Object named(Fields a, IntFunction<Object> slots) {
        return slots.apply(((Number) a.raw("entity")).intValue());
    }

    private static <T> Holder<T> registered(Fields a, String field, net.minecraft.core.Registry<T> registry, String kind) {
        Object v = a.required(field, "an id like " + kind);
        Identifier id = v instanceof String s ? Identifier.tryParse(s) : null;
        if (id == null) throw a.wrong(field, "an id like " + kind, v);
        var found = registry.get(id);
        if (found.isEmpty()) {
            List<String> names = new ArrayList<>();
            for (Identifier known : registry.keySet()) names.add(Entities.shortId(known));
            List<String> close = Fields.closeNames(Entities.shortId(id), names);
            // FORMAT: an effect or attribute id that doesn't exist, with close names
            throw new IllegalArgumentException(a.what() + ": " + field + ": there is no \"" + v + "\""
                    + (close.isEmpty() ? "" : " (did you mean " + String.join(", ", close) + "?)"));
        }
        return found.get();
    }

    // ---- effects ----

    /**
     * add_effect{ entity = , effect = , amplifier = , duration = , ambient = , particles = , icon = }: as /effect give,
     * with every setting of vanilla's MobEffectInstance. duration in seconds (math.huge: forever), default 30 as
     * /effect. false if the entity is gone, has no effects (no health) or vanilla refused it (immune, or a stronger one).
     */
    public static boolean addEffect(Object wire, IntFunction<Object> slots) {
        Fields a = new Fields("add_effect{}", wire);
        Object slotValue = named(a, slots);
        Holder<MobEffect> effect = registered(a, "effect", BuiltInRegistries.MOB_EFFECT, "\"speed\"");
        int amplifier = a.whole("amplifier", 0, 0, 255);
        double seconds = a.number("duration", 30);
        // FORMAT: an effect duration below 0
        if (!(seconds >= 0)) throw a.wrong("duration", "seconds, 0 or more (math.huge: forever)", a.raw("duration"));
        int ticks = seconds == Double.POSITIVE_INFINITY ? MobEffectInstance.INFINITE_DURATION : (int) Math.min(Integer.MAX_VALUE, Math.round(seconds * 20));
        boolean ambient = a.bool("ambient", false), particles = a.bool("particles", true), icon = a.bool("icon", true);
        a.done();
        if (!(Entities.entity(slotValue) instanceof LivingEntity living)) return false;
        return living.addEffect(new MobEffectInstance(effect, ticks, amplifier, ambient, particles, icon), EntityPotionEffectEvent.Cause.PLUGIN);
    }

    /** clear_effect{ entity = , effect = }: that effect, or every effect without one. false if there was nothing to take. */
    public static boolean clearEffect(Object wire, IntFunction<Object> slots) {
        Fields a = new Fields("clear_effect{}", wire);
        Object slotValue = named(a, slots);
        Holder<MobEffect> effect = a.has("effect") ? registered(a, "effect", BuiltInRegistries.MOB_EFFECT, "\"speed\"") : null;
        a.done();
        if (!(Entities.entity(slotValue) instanceof LivingEntity living)) return false;
        return effect == null ? living.removeAllEffects(EntityPotionEffectEvent.Cause.PLUGIN)
                : living.removeEffect(effect, EntityPotionEffectEvent.Cause.PLUGIN);
    }

    // ---- attributes ----

    private static final Map<String, AttributeModifier.Operation> OPERATIONS = new LinkedHashMap<>();

    static {
        for (AttributeModifier.Operation o : AttributeModifier.Operation.values()) OPERATIONS.put(o.getSerializedName(), o);
    }

    /**
     * modify_entity{ attributes = { scale = 2, movement_speed = { base = 0.3, add_modifier = { id = "my:fast",
     * amount = 0.1 }, remove_modifier = "my:slow", modifiers = { ... } } } } (jft 2026-11-29: attributes are a field,
     * modify_attribute{ } is gone). A number is the base value. modifiers (the list entity.attributes reads) replaces
     * the saved modifiers; its entries with saved = false come from equipment, effects or sprinting and are skipped, so
     * a read table goes back in (e.blueprint). value and default are read only and ignored. As vanilla's /attribute:
     * AttributeInstance setBaseValue, addOrReplacePermanentModifier, removeModifier. null for entities without
     * attributes; an attribute this entity doesn't have is ignored.
     */
    static Runnable attributes(Fields a, String f, net.minecraft.world.entity.Entity e) {
        Fields t = a.table(f);
        List<Runnable> sets = new ArrayList<>();
        LivingEntity living = e instanceof LivingEntity l ? l : null;
        for (Map.Entry<Object, Object> entry : t.entries().entrySet()) {
            String key = String.valueOf(entry.getKey());
            String field = f + "." + key;
            Identifier id = Identifier.tryParse(key);
            var found = id == null ? java.util.Optional.<Holder.Reference<Attribute>>empty() : BuiltInRegistries.ATTRIBUTE.get(id);
            if (found.isEmpty()) {
                List<String> names = new ArrayList<>();
                for (Identifier known : BuiltInRegistries.ATTRIBUTE.keySet()) names.add(Entities.shortId(known));
                List<String> close = Fields.closeNames(key, names);
                // FORMAT: an attribute id that doesn't exist, with close names
                throw new IllegalArgumentException(a.what() + ": " + field + ": there is no attribute \"" + key + "\""
                        + (close.isEmpty() ? "" : " (did you mean " + String.join(", ", close) + "?)"));
            }
            Holder<Attribute> attribute = found.get();
            Object v = entry.getValue();
            Double base = null;
            List<AttributeModifier> replace = null;
            List<AttributeModifier> add = new ArrayList<>();
            List<Identifier> remove = new ArrayList<>();
            if (v instanceof Number n) {
                base = n.doubleValue();
            } else if (v instanceof Wire.Table) {
                Fields one = new Fields(a.what() + ": " + field, v);
                if (one.has("base")) base = one.number("base", 0);
                one.raw("value"); // read only: ignored, so a read table goes back in
                one.raw("default");
                if (one.has("modifiers")) {
                    replace = new ArrayList<>();
                    for (Object m : one.list("modifiers")) {
                        if (m instanceof Wire.Table mt && Boolean.FALSE.equals(mt.hash.get("saved"))) continue;
                        replace.add(modifier(one, "modifiers", m));
                    }
                }
                if (one.has("add_modifier")) for (Object m : oneOrList(one, "add_modifier")) add.add(modifier(one, "add_modifier", m));
                if (one.has("remove_modifier")) {
                    for (Object r : oneOrList(one, "remove_modifier")) {
                        Identifier rid = r instanceof String s ? Identifier.tryParse(s) : null;
                        if (rid == null) throw one.wrong("remove_modifier", "a modifier id like \"my:boost\" or a list of them", r);
                        remove.add(rid);
                    }
                }
                one.done();
            } else {
                throw a.wrong(field, "a number (the base) or { base = , add_modifier = , remove_modifier = , modifiers = }", v);
            }
            // FORMAT: attribute base that isn't finite
            if (base != null && !Double.isFinite(base)) throw a.wrong(field, "a finite base", base);
            if (living == null) continue;
            var instance = living.getAttribute(attribute);
            if (instance == null) continue; // an attribute this entity doesn't have: ignored
            Double newBase = base;
            List<AttributeModifier> all = replace;
            sets.add(() -> {
                if (newBase != null) instance.setBaseValue(newBase); // vanilla keeps it in the attribute's range
                if (all != null) {
                    for (AttributeModifier old : List.copyOf(instance.getPermanentModifiers())) instance.removeModifier(old.id());
                    for (AttributeModifier m : all) instance.addOrReplacePermanentModifier(m);
                }
                for (Identifier rid : remove) instance.removeModifier(rid);
                for (AttributeModifier m : add) instance.addOrReplacePermanentModifier(m);
            });
        }
        if (living == null) return null;
        return () -> { for (Runnable s : sets) s.run(); };
    }

    /** A field that takes one value or a list of them (a plain table with only list entries is a list). */
    private static List<Object> oneOrList(Fields a, String f) {
        Object v = a.raw(f);
        if (v instanceof Wire.Table t && t.kind < 0 && t.hash.isEmpty() && !t.array.isEmpty()) return new ArrayList<>(t.array);
        return List.of(v);
    }

    /** { id = "my:boost", amount = 0.1, operation = "add_multiplied_base" } (operation default add_value). */
    private static AttributeModifier modifier(Fields outer, String field, Object v) {
        if (!(v instanceof Wire.Table t) || t.kind >= 0) {
            throw outer.wrong(field, "{ id = \"my:boost\", amount = number, operation = \"add_value\" } or a list of them", v);
        }
        Fields m = new Fields(outer.what() + ": " + field, t);
        m.raw("saved"); // read only (entity.attributes reads it): ignored
        Object rawId = m.required("id", "a modifier id like \"my:boost\"");
        Identifier id = rawId instanceof String s ? Identifier.tryParse(s) : null;
        if (id == null) throw m.wrong("id", "a modifier id like \"my:boost\"", rawId);
        m.required("amount", "a number");
        double amount = m.number("amount", 0);
        if (!Double.isFinite(amount)) throw m.wrong("amount", "a finite number", m.raw("amount"));
        AttributeModifier.Operation op = m.choice("operation", OPERATIONS, AttributeModifier.Operation.ADD_VALUE);
        m.done();
        return new AttributeModifier(id, amount, op);
    }

    // ---- clientside_modify_entity{ } ----

    /**
     * The fields clientside_modify_entity{ } can show: those vanilla sends as entity data (they go through a copy of
     * the entity, see clientsideModify), plus these four that are about a player's own game or the tab list.
     */
    private static final Set<String> DATA_FIELDS = Set.of("custom_name", "custom_name_visible", "glowing", "silent",
            "gravity", "visible", "fire_time", "freeze_time", "air", "health", "absorption", "left_handed",
            "display_data", "baby");
    private static final Set<String> PLAYER_FIELDS = Set.of("gamemode", "flying", "can_fly", "fly_speed", "tab_name");

    /** DATA_FIELDS plus the component fields (variant, collar, profile, ...: vanilla sends them as entity data). */
    private static Set<String> shown;

    private static Set<String> dataFields() {
        if (shown == null) {
            Set<String> all = new java.util.TreeSet<>(DATA_FIELDS);
            all.addAll(Entities.componentFields());
            shown = Set.copyOf(all);
        }
        return shown;
    }

    /**
     * clientside_modify_entity{ entity = , player(s) = , ...fields }: only the viewers' games are told another value;
     * the server's entity stays as it is. Entity data: a copy of the entity (never in a world: a fresh one of the same
     * type, or a player object without a connection) takes the entity's current data, the changes run on the copy
     * through modify_entity{ }'s own code, and only what changed goes to the viewers as vanilla's entity data packet,
     * with the real entity's number. gamemode: the viewer who is that player gets vanilla's game mode event, every
     * viewer the tab list's game mode; flying, can_fly, fly_speed: the player's own abilities packet (only when the
     * player is a viewer); tab_name: the tab list's name. The server sends its own value again whenever that value
     * changes on the server (the flags byte holds sneaking, sprinting, burning and glowing together). false if the
     * entity is gone.
     */
    public static boolean clientsideModify(Object wire, IntFunction<Object> slots) {
        Fields a = new Fields("clientside_modify_entity{}", wire);
        Object slotValue = named(a, slots);
        List<ServerPlayer> viewers = viewers(a, slots);
        List<String> given = Entities.given(a);
        for (String f : given) {
            if (!dataFields().contains(f) && !PLAYER_FIELDS.contains(f)) {
                // FORMAT: a field clientside_modify_entity{} can't show, with the ones it can
                List<String> can = new ArrayList<>(dataFields());
                can.addAll(PLAYER_FIELDS);
                can.sort(null);
                throw new IllegalArgumentException("clientside_modify_entity{}: " + f + " can't be shown to some players only"
                        + " (the games don't get it, or only the server uses it); it takes " + String.join(", ", can));
            }
        }
        // FORMAT: clientside_modify_entity{} with nothing to change
        if (given.isEmpty()) throw new IllegalArgumentException("clientside_modify_entity{}: nothing to change");
        Entity e = Entities.entity(slotValue);
        GameType mode = a.has("gamemode") ? Entities.gameType(a, "gamemode") : null;
        Component tabName = a.has("tab_name") ? Entities.text(a, "tab_name", slots) : null;
        Boolean flying = a.has("flying") ? a.bool("flying", false) : null, canFly = a.has("can_fly") ? a.bool("can_fly", false) : null;
        Float flySpeed = a.has("fly_speed") ? (float) a.number("fly_speed", 0) : null;
        Entity copy = e == null ? null : copyOf(e);
        List<Runnable> changes = copy == null ? List.of() : Entities.prepareOnly(a, copy, slots, dataFields());
        a.done();
        if (e == null) return false;
        copy.getEntityData().packDirty(); // what the copy took over is no change
        for (Runnable c : changes) c.run();
        copy.setSharedFlagOnFire(copy.getRemainingFireTicks() > 0); // the burning flag follows fire_time (vanilla does it each tick)
        List<Packet<? super ClientGamePacketListener>> packets = new ArrayList<>();
        var data = copy.getEntityData().packDirty();
        if (data != null) packets.add(new ClientboundSetEntityDataPacket(e.getId(), data));
        if (e instanceof ServerPlayer p) {
            if (mode != null) packets.add(info(p, ClientboundPlayerInfoUpdatePacket.Action.UPDATE_GAME_MODE, mode, null));
            if (a.has("tab_name")) packets.add(info(p, ClientboundPlayerInfoUpdatePacket.Action.UPDATE_DISPLAY_NAME, p.gameMode(), tabName));
        }
        Packets.send(viewers, packets);
        if (e instanceof ServerPlayer p && viewers.contains(p)) {
            List<Packet<? super ClientGamePacketListener>> own = new ArrayList<>();
            if (mode != null) own.add(new ClientboundGameEventPacket(ClientboundGameEventPacket.CHANGE_GAME_MODE, mode.getId()));
            if (flying != null || canFly != null || flySpeed != null) {
                Abilities ab = new Abilities();
                ab.apply(p.getAbilities().pack());
                if (canFly != null) ab.mayfly = canFly;
                if (flying != null) ab.flying = flying;
                if (flySpeed != null) ab.setFlyingSpeed(flySpeed);
                own.add(new ClientboundPlayerAbilitiesPacket(ab));
            }
            Packets.send(List.of(p), own);
        }
        return true;
    }

    /** A copy for the entity data: a new entity of the type (never added to a world) holding e's current data. */
    private static Entity copyOf(Entity e) {
        ServerLevel level = (ServerLevel) e.level();
        Entity copy;
        if (e instanceof ServerPlayer p) {
            copy = new ServerPlayer(MinecraftServer.getServer(), level, p.getGameProfile(), p.clientInformation());
        } else {
            copy = e.getType().create(level, EntitySpawnReason.COMMAND);
            // FORMAT: an entity vanilla can't make a copy of
            if (copy == null) throw new IllegalArgumentException("clientside_modify_entity{}: a " + e.getType() + " can't be copied");
        }
        copy.getEntityData().assignValues(e.getEntityData().packAll());
        copy.setRemainingFireTicks(e.getRemainingFireTicks());
        return copy;
    }

    /** The tab list's entry of a player with another game mode or name (the packet sends only the action's part). */
    private static ClientboundPlayerInfoUpdatePacket info(ServerPlayer p, ClientboundPlayerInfoUpdatePacket.Action action, GameType mode, Component name) {
        var entry = new ClientboundPlayerInfoUpdatePacket.Entry(p.getUUID(), p.getGameProfile(), true, p.connection.latency(),
                mode, name, true, 0, null);
        return new ClientboundPlayerInfoUpdatePacket(EnumSet.of(action), entry);
    }

    /** player = slot or players = { slots } (Lua checked them): the online ones. */
    private static List<ServerPlayer> viewers(Fields a, IntFunction<Object> slots) {
        Object one = a.raw("player");
        List<Object> list = one != null ? List.of(one) : a.list(a.raw("players"), "players");
        List<ServerPlayer> out = new ArrayList<>();
        for (Object slot : list) {
            ServerPlayer p = MinecraftServer.getServer().getPlayerList().getPlayer((UUID) slots.apply(((Number) slot).intValue()));
            if (p != null) out.add(p);
        }
        return out;
    }
}
