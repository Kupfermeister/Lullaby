package io.github.kupfermeister.lullaby.nms;

import io.github.kupfermeister.lullaby.debug.SilentErrors;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.invoke.VarHandle;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.WeakHashMap;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityReference;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.ai.goal.GoalSelector;
import net.minecraft.world.entity.ai.navigation.GroundPathNavigation;
import net.minecraft.world.entity.ai.navigation.PathNavigation;
import net.minecraft.world.entity.decoration.Mannequin;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.pathfinder.PathType;
import org.bukkit.Bukkit;
import org.bukkit.NamespacedKey;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.Plugin;

/**
 * register_entity{ }: entity kinds. A kind is what every entity of it is (its carrier, brain and motor); a blueprint
 * is how one of them starts. New kinds have their own id ("lullaby:wanderer") and are real entities of their carrier,
 * saved as the carrier with the id in their plugin data ({@link #KEY}), so removing Lullaby leaves the carrier. A
 * vanilla id ("pig") changes every entity of that type.
 *
 * <p>Brain: vanilla's goals of a base type ({@code brain = "minecraft:pig"}), edited with {@link Goals}. Motor:
 * vanilla's own settable values of the navigation and the body turn. Nothing here is invented: every field is a
 * vanilla setter or a vanilla list.
 *
 * <p>Two kinds of carrier:
 * <ul>
 * <li>A mob (pig, zombie, ...): its own goal lists are edited in place when it enters a world and when the kinds
 * change (a reload). Its brain base must be its own type.</li>
 * <li>A mannequin: not a mob, so it has no goals at all. Every mannequin is made as {@link Body}, Lullaby's subclass,
 * through Mannequin's own factory field ({@code Mannequin.constructor}, protected static, made to be swapped; installed
 * at plugin load, before any world loads). A Body whose kind has a brain keeps a hidden mob of the brain's base (the
 * shadow: made by vanilla, never added to a world, so nothing else sees, saves or ticks it), and in its own AI step
 * (LivingEntity.serverAiStep, empty for mannequins) copies its state into the shadow, runs the shadow's vanilla AI step
 * (its despawn check, then Mob.serverAiStep: sensing, goals, navigation, move, look and jump controls) and copies the
 * inputs back (forward, strafe, jump, speed, walking direction, head, pitch). Vanilla's own jump and travel then move the mannequin; after
 * them the shadow turns its body (Mob.tickHeadTurn) and that body becomes the mannequin's facing. Without a kind it
 * is a plain mannequin (one number compared per tick).</li>
 * </ul>
 *
 * <p>Main thread only. Kinds are declared while scripts load ({@link #begin}, {@link #register}) and take effect when
 * the load ends ({@link #declared}), all at once.
 */
public final class EntityKinds {

    private EntityKinds() {
    }

    /** Where a new kind's id lives in an entity's plugin data. */
    static final NamespacedKey KEY = new NamespacedKey("lullaby", "entity");
    private static final String WHAT = "register_entity{}";

    /** Problems found while running (a vanilla goal that failed), shown as normal reports. Set by Engine. */
    public static volatile SavedData.Reporter reporter;

    // ---- kinds ----

    /** One edit layer of a brain: its goal list and target goal list edits. */
    record Layer(Goals.ListEdit goals, Goals.ListEdit targets) {
    }

    /** A brain: vanilla's goals of {@code base}, then each layer's edits in order (a from = kind's first). */
    record Brain(EntityType<?> base, List<Layer> layers) {
    }

    /** The motor's values; null fields keep vanilla's. */
    record Motor(Boolean canOpenDoors, Boolean canPassDoors, Boolean canFloat, Boolean canWalkOverFences,
                 Map<PathType, Float> malus, Float maxVisitedNodesMultiplier, Float requiredPathLength) {
        static final Motor NONE = new Motor(null, null, null, null, Map.of(), null, null);

        boolean empty() {
            return this.equals(NONE);
        }

        Motor then(Motor child) {
            Map<PathType, Float> m = new EnumMap<>(PathType.class);
            m.putAll(malus);
            m.putAll(child.malus);
            return new Motor(or(child.canOpenDoors, canOpenDoors), or(child.canPassDoors, canPassDoors),
                    or(child.canFloat, canFloat), or(child.canWalkOverFences, canWalkOverFences), m,
                    or(child.maxVisitedNodesMultiplier, maxVisitedNodesMultiplier), or(child.requiredPathLength, requiredPathLength));
        }

        private static <T> T or(T a, T b) {
            return a != null ? a : b;
        }
    }

    /** A kind. {@code isNew}: its own id (made by summon{ type = id }); else a vanilla type changed. */
    record Kind(String id, boolean isNew, EntityType<?> carrier, Brain brain, Motor motor) {
    }

    private static Map<String, Kind> kinds = Map.of();
    private static Map<String, Kind> next;
    /** Goes up each time the kinds change, so entities find their kind again. */
    private static int kindsVersion;

    /** A load begins: register_entity{ } fills a new table. */
    public static void begin() {
        next = new LinkedHashMap<>();
    }

    /** The kinds as scripts see them now: while loading, those declared so far in this load. */
    private static Map<String, Kind> current() {
        return next != null ? next : kinds;
    }

    /**
     * register_entity{ id = , from = , carrier = , brain = , motor = } while scripts load: checks everything at once
     * (the goals on a throwaway body of the brain's base) and keeps the kind for {@link #declared}.
     */
    public static void register(Object wire) {
        // FORMAT: register_entity{} after loading
        if (next == null) throw new IllegalStateException(WHAT + " works only while scripts load (at the top of a file)");
        Fields a = new Fields(WHAT, wire);
        String idText = a.text("id", null);
        if (idText == null) a.required("id", "an id like \"lullaby:wanderer\" or a vanilla one like \"pig\"");
        Identifier id = Identifier.tryParse(idText);
        if (id == null) throw a.wrong("id", "an id like \"lullaby:wanderer\" or \"pig\"", idText);
        EntityType<?> vanilla = BuiltInRegistries.ENTITY_TYPE.getOptional(id).orElse(null);
        boolean isNew = vanilla == null;
        // FORMAT: register_entity id in minecraft: that is no vanilla entity
        if (isNew && id.getNamespace().equals("minecraft")) throw new IllegalArgumentException(WHAT + ": id: there is no vanilla entity \""
                + idText + "\" (a new entity needs its own namespace, like \"lullaby:" + id.getPath() + "\")");
        String full = id.toString();
        // FORMAT: register_entity of the same id twice in one load
        if (next.containsKey(full)) throw new IllegalArgumentException(WHAT + ": " + full + " is declared twice");

        Kind parent = null;
        if (a.has("from")) {
            String f = a.text("from", null);
            Identifier fid = f == null ? null : Identifier.tryParse(f);
            parent = fid == null ? null : next.get(fid.toString());
            // FORMAT: register_entity from a kind not declared (yet)
            if (parent == null) throw new IllegalArgumentException(WHAT + ": from: no register_entity{ } \"" + f
                    + "\" before this one (declare it first)");
        }

        EntityType<?> carrier;
        if (a.has("carrier")) {
            // FORMAT: register_entity carrier on a vanilla id
            if (!isNew) throw new IllegalArgumentException(WHAT + ": carrier is only for new entities (" + full + " is vanilla's own)");
            carrier = Entities.type(a, "carrier", WHAT);
        } else if (parent != null) {
            carrier = parent.carrier();
        } else if (isNew) {
            a.required("carrier", "the vanilla entity it is, like \"mannequin\" or \"pig\"");
            return;
        } else {
            carrier = vanilla;
        }
        ServerLevel level = MinecraftServer.getServer().overworld();
        Entity probe = carrier.create(level, EntitySpawnReason.LOAD);
        boolean mobCarrier = probe instanceof Mob;
        boolean mannequin = probe instanceof Mannequin;

        Brain brain = parent != null && parent.carrier() == carrier ? parent.brain() : null;
        if (a.has("brain")) brain = brain(a, brain, carrier, mobCarrier, mannequin, level);
        Motor motor = parent != null ? parent.motor() : Motor.NONE;
        Fields m = a.table("motor");
        if (m != null) {
            // FORMAT: motor on a carrier that has none
            if (!mobCarrier && !mannequin) throw new IllegalArgumentException(WHAT + ": motor: a " + carrier.toShortString()
                    + " has no motor (only mobs and mannequins move by themselves)");
            motor = motor.then(motor(m));
        }
        a.has("id");
        a.done();
        if (!motor.empty() && mannequin && brain == null) {
            // FORMAT: navigation values on a mannequin without brain
            throw new IllegalArgumentException(WHAT + ": motor: a mannequin walks only with a brain, so its path values need brain = ");
        }
        next.put(full, new Kind(full, isNew, carrier, brain, motor));
    }

    private static Brain brain(Fields a, Brain inherited, EntityType<?> carrier, boolean mobCarrier, boolean mannequin, ServerLevel level) {
        // FORMAT: brain on a carrier that can't have one
        if (!mobCarrier && !mannequin) throw new IllegalArgumentException(WHAT + ": brain: a " + carrier.toShortString()
                + " can't have a brain (only mobs and mannequins can)");
        Object raw = a.raw("brain");
        EntityType<?> base;
        Fields edits = null;
        if (raw instanceof String s) {
            base = baseType(a, "brain", s);
        } else {
            edits = a.table("brain");
            if (edits == null) throw a.wrong("brain", "an entity id like \"pig\" or a table { base = , goals = , target_goals = }", raw);
            if (edits.has("base")) {
                base = baseType(edits, "base", edits.text("base", null));
            } else if (inherited != null) {
                base = inherited.base();
            } else if (mobCarrier) {
                base = carrier;
            } else {
                edits.required("base", "the entity whose brain it starts from, like \"pig\"");
                return null;
            }
        }
        // FORMAT: a mob carrier with another mob's brain
        if (mobCarrier && base != carrier) throw new IllegalArgumentException(WHAT + ": brain: a " + carrier.toShortString()
                + " carrier can take only its own brain so far (a mannequin carrier can take any mob's)");
        List<Layer> layers = new ArrayList<>(inherited != null && inherited.base() == base && (edits != null && !edits.has("base"))
                ? inherited.layers() : List.of());
        if (edits != null) {
            Mob body = shadowOf(base, level);
            for (Layer l : layers) applyLayer(body, l);
            Fields g = edits.table("goals");
            Goals.ListEdit goals = g == null ? Goals.ListEdit.NONE : Goals.read(g, goalSelector(body), body);
            Goals.apply(goalSelector(body), goals, body);
            Fields t = edits.table("target_goals");
            Goals.ListEdit targets = t == null ? Goals.ListEdit.NONE : Goals.read(t, targetSelector(body), body);
            edits.has("base");
            edits.done();
            layers.add(new Layer(goals, targets));
        }
        return new Brain(base, List.copyOf(layers));
    }

    private static EntityType<?> baseType(Fields f, String field, String text) {
        Identifier id = text == null ? null : Identifier.tryParse(text);
        EntityType<?> t = id == null ? null : BuiltInRegistries.ENTITY_TYPE.getOptional(id).orElse(null);
        // FORMAT: brain base that is no vanilla entity (custom AIs come later)
        if (t == null) throw new IllegalArgumentException(f.what() + ": " + field + ": there is no vanilla entity \"" + text + "\"");
        Entity e = t.create(MinecraftServer.getServer().overworld(), EntitySpawnReason.LOAD);
        // FORMAT: brain base that has no brain
        if (!(e instanceof Mob)) throw new IllegalArgumentException(f.what() + ": " + field + ": a " + t.toShortString()
                + " has no brain (only mobs have one)");
        return t;
    }

    private static Motor motor(Fields m) {
        Boolean open = m.has("can_open_doors") ? m.bool("can_open_doors", false) : null;
        Boolean pass = m.has("can_pass_doors") ? m.bool("can_pass_doors", false) : null;
        Boolean flt = m.has("can_float") ? m.bool("can_float", false) : null;
        Boolean fences = m.has("can_walk_over_fences") ? m.bool("can_walk_over_fences", false) : null;
        Map<PathType, Float> malus = new EnumMap<>(PathType.class);
        Fields mal = m.table("pathfinding_malus");
        if (mal != null) {
            Map<String, PathType> names = new LinkedHashMap<>();
            for (PathType p : PathType.values()) names.put(p.name().toLowerCase(Locale.ROOT), p);
            for (Object key : new ArrayList<>(mal.entries().keySet())) {
                PathType p = key instanceof String s ? names.get(s) : null;
                // FORMAT: pathfinding_malus key that is no path type
                if (p == null) throw new IllegalArgumentException(mal.what() + ": unknown path type " + Fields.got(key)
                        + " (vanilla's are " + Fields.names(names) + ")");
                malus.put(p, (float) mal.number((String) key, 0));
            }
            mal.done();
        }
        Float visited = m.has("max_visited_nodes_multiplier") ? (float) m.number("max_visited_nodes_multiplier", 1) : null;
        Float length = m.has("required_path_length") ? (float) m.number("required_path_length", 16) : null;
        m.done();
        return new Motor(open, pass, flt, fences, Map.copyOf(malus), visited, length);
    }

    /** The load ended: the declared kinds replace the old ones, and every loaded mob of a changed kind is redone. */
    public static void declared() {
        if (next == null) return;
        kinds = Map.copyOf(next);
        next = null;
        kindsVersion++;
        for (ServerLevel level : MinecraftServer.getServer().getAllLevels()) {
            for (Entity e : level.getAllEntities()) if (e instanceof Mob mob) refresh(mob);
        }
    }

    /** The kind a summon{ } / blueprint{ } type text names, if it is a new kind ("lullaby:wanderer"); else null. */
    static Kind named(Object text) {
        if (!(text instanceof String s)) return null;
        Identifier id = Identifier.tryParse(s);
        if (id == null) return null;
        Kind k = current().get(id.toString());
        return k != null && k.isNew() ? k : null;
    }

    /** Marks a just-made entity (not in a world yet) as one of a new kind. */
    static void mark(Entity e, Kind k) {
        e.getBukkitEntity().getPersistentDataContainer().set(KEY, PersistentDataType.STRING, k.id());
    }

    /** The new kind's id in an entity's plugin data, or null. */
    private static String markOf(Entity e) {
        return e.getBukkitEntity().getPersistentDataContainer().get(KEY, PersistentDataType.STRING);
    }

    /** entity.type: a new kind's id ("lullaby:wanderer"), else vanilla's ("minecraft:pig"). */
    static String typeName(Entity e) {
        String mark = e instanceof Mob || e instanceof Mannequin ? markOf(e) : null;
        return mark != null ? mark : EntityType.getKey(e.getType()).toString();
    }

    /** An entity's kind now: its mark, else its vanilla type's changes; null if neither. */
    static Kind kindOf(Entity e) {
        String mark = markOf(e);
        if (mark != null) return kinds.get(mark); // a mark no script declares anymore: a plain carrier
        return kinds.get(EntityType.getKey(e.getType()).toString());
    }

    // ---- mob carriers: edited in place ----

    /**
     * What a mob's motor values were before Lullaby changed it, and whether its goals were edited, so a removed or
     * changed kind gives vanilla's back. Kept while the mob lives (a mob loaded again starts as vanilla anyway).
     */
    private record Vanilla(Map<PathType, Float> malus, boolean open, boolean pass, boolean floats, boolean fences,
                           float requiredPathLength, boolean goalsEdited) {
        static Vanilla of(Mob mob) {
            PathNavigation nav = mob.getNavigation();
            var n = nav.getNodeEvaluator();
            return new Vanilla(Map.copyOf(malusOf(mob)), n != null && n.canOpenDoors(), n == null || n.canPassDoors(),
                    nav.canFloat(), n != null && n.canWalkOverFences(), (float) REQUIRED_PATH_LENGTH.get(nav), false);
        }

        Vanilla edited(boolean goals) {
            return new Vanilla(malus, open, pass, floats, fences, requiredPathLength, goals);
        }

        void restore(Mob mob) {
            PathNavigation nav = mob.getNavigation();
            nav.setCanOpenDoors(open);
            if (nav.getNodeEvaluator() != null) nav.getNodeEvaluator().setCanPassDoors(pass);
            nav.setCanFloat(floats);
            if (nav instanceof GroundPathNavigation ground) ground.setCanWalkOverFences(fences);
            nav.resetMaxVisitedNodesMultiplier();
            nav.setRequiredPathLength(requiredPathLength);
            malusOf(mob).clear();
            malusOf(mob).putAll(malus);
        }
    }

    private static final Map<Mob, Vanilla> CHANGED = new WeakHashMap<>();

    /** Puts a mob's kind on it, or gives back vanilla's if it had one and has none now. */
    private static void refresh(Mob mob) {
        if (kinds.isEmpty() && CHANGED.isEmpty()) return;
        Kind k = kindOf(mob);
        boolean goals = k != null && k.brain() != null && !k.brain().layers().isEmpty();
        boolean motor = k != null && !k.motor().empty();
        Vanilla before = CHANGED.get(mob);
        if (before == null && !goals && !motor) return;
        try {
            if (before == null) {
                before = Vanilla.of(mob); // as vanilla made it: its goals are vanilla's too
            } else {
                // back to vanilla first: the goals if they were edited (vanilla's own setup again), then the motor values
                if (before.goalsEdited()) freshGoals(mob);
                before.restore(mob);
            }
            if (goals) for (Layer l : k.brain().layers()) applyLayer(mob, l);
            if (motor) applyMotor(mob, k.motor());
            if (goals || motor) CHANGED.put(mob, before.edited(goals));
            else CHANGED.remove(mob);
        } catch (Throwable t) {
            problem(k != null ? k.id() : EntityType.getKey(mob.getType()).toString(), t);
        }
    }

    /** Vanilla's goals again, as the mob's own setup makes them (Mob.registerGoals). */
    private static void freshGoals(Mob mob) throws Throwable {
        goalSelector(mob).removeAllGoals(g -> true);
        targetSelector(mob).removeAllGoals(g -> true);
        NAVIGATION.set(mob, (PathNavigation) CREATE_NAVIGATION.invoke(mob, mob.level()));
        REGISTER_GOALS.invoke(mob);
    }

    private static void applyLayer(Mob body, Layer l) {
        Goals.apply(goalSelector(body), l.goals(), body);
        Goals.apply(targetSelector(body), l.targets(), body);
    }

    private static void applyMotor(Mob body, Motor m) {
        PathNavigation nav = body.getNavigation();
        if (m.canOpenDoors() != null) nav.setCanOpenDoors(m.canOpenDoors());
        if (m.canPassDoors() != null && nav.getNodeEvaluator() != null) nav.getNodeEvaluator().setCanPassDoors(m.canPassDoors());
        if (m.canFloat() != null) nav.setCanFloat(m.canFloat());
        if (m.canWalkOverFences() != null && nav instanceof GroundPathNavigation ground) ground.setCanWalkOverFences(m.canWalkOverFences());
        for (Map.Entry<PathType, Float> e : m.malus().entrySet()) body.setPathfindingMalus(e.getKey(), e.getValue());
        if (m.maxVisitedNodesMultiplier() != null) nav.setMaxVisitedNodesMultiplier(m.maxVisitedNodesMultiplier());
        if (m.requiredPathLength() != null) nav.setRequiredPathLength(m.requiredPathLength());
    }

    /** A mob that enters a world (spawned or loaded with its chunk) gets its kind. */
    public static void start(Plugin plugin) {
        Bukkit.getPluginManager().registerEvent(com.destroystokyo.paper.event.entity.EntityAddToWorldEvent.class, new Listener() { },
                EventPriority.LOWEST, (l, e) -> {
                    if (e instanceof com.destroystokyo.paper.event.entity.EntityAddToWorldEvent add
                            && ((org.bukkit.craftbukkit.entity.CraftEntity) add.getEntity()).getHandle() instanceof Mob mob) refresh(mob);
                }, plugin);
    }

    // ---- mannequin carriers: Body and its shadow ----

    /** Every mannequin from plugin load on is one of these (Mannequin's factory field); see the class comment. */
    public static void install() {
        Body.install();
    }

    /** Lullaby's mannequin: a plain mannequin unless its kind has a brain or a motor. */
    public static final class Body extends Mannequin {
        private int seen = -1;
        private Kind kind;
        private Mob shadow;
        private boolean broken;

        Body(EntityType<Mannequin> type, Level level) {
            super(type, level);
        }

        static void install() {
            constructor = Body::new;
        }

        private Kind kind() {
            if (seen != kindsVersion) {
                seen = kindsVersion;
                kind = kindOf(this);
                shadow = null;
                broken = false;
            }
            return kind;
        }

        /**
         * After vanilla's tick (its AI step, then travel: the mannequin has moved), the shadow turns its body as
         * vanilla turns a mob's body after its move (Mob.tickHeadTurn: its BodyRotationControl, the body follows the
         * walking direction or, standing, the head). Players' games turn a mannequin's body only after its facing
         * (vanilla sends no body turn), so that body becomes the mannequin's facing.
         */
        @Override
        public void tick() {
            super.tick();
            Mob s = shadow;
            if (s == null || broken || isRemoved()) return;
            try {
                s.setPos(getX(), getY(), getZ());
                s.xo = xo;
                s.yo = yo;
                s.zo = zo;
                TICK_HEAD_TURN.invoke(s, 0f);
                setYRot(s.yBodyRot);
                setYHeadRot(s.getYHeadRot());
                setYBodyRot(s.yBodyRot);
            } catch (Throwable t) {
                broken = true;
                Kind k = kind;
                problem(k != null ? k.id() : "mannequin", t);
            }
        }

        @Override
        protected void serverAiStep() {
            super.serverAiStep();
            Kind k = kind();
            if (k == null || k.brain() == null || broken) return;
            try {
                think(this, k);
            } catch (Throwable t) {
                broken = true; // stays a plain mannequin until the kinds change (a reload)
                problem(k.id(), t);
            }
        }
    }

    /** A new shadow of the brain's base for one mannequin: vanilla's goals, the kind's edits and motor. */
    private static Mob makeShadow(Body host, Kind k) {
        Mob s = shadowOf(k.brain().base(), (ServerLevel) host.level());
        for (Layer l : k.brain().layers()) applyLayer(s, l);
        applyMotor(s, k.motor());
        s.setPersistenceRequired(); // its carrier is what lives in the world, and a mannequin never despawns
        s.setYRot(host.getYRot());
        return s;
    }

    /** A mob of the type, made by vanilla in a world but never added to it (its goals are set up then). */
    private static Mob shadowOf(EntityType<?> type, ServerLevel level) {
        Entity e = type.create(level, EntitySpawnReason.LOAD);
        if (!(e instanceof Mob mob)) throw new IllegalStateException("Lullaby bug: " + type.toShortString() + " made no mob");
        return mob;
    }

    /** One AI step of a mannequin with a brain: state into the shadow, vanilla's mob AI step, inputs back out. */
    private static void think(Body host, Kind k) throws Throwable {
        Mob s = host.shadow;
        if (s == null || s.level() != host.level()) s = host.shadow = makeShadow(host, k);
        // in: the shadow is where the mannequin is, its body turned the way the mannequin faces (the facing is
        // where bodyTurn put the shadow's body, or where a command turned it), in the same water and fire. Its
        // own walking direction (yRot) stays its own; its size is its own type's.
        s.setPos(host.getX(), host.getY(), host.getZ());
        s.setDeltaMovement(host.getDeltaMovement());
        s.setOnGround(host.onGround());
        s.setXRot(host.getXRot());
        s.setYHeadRot(host.getYHeadRot());
        s.setYBodyRot(host.getYRot());
        s.tickCount = host.tickCount;
        FIRST_TICK.set(s, (boolean) FIRST_TICK.get(host));
        s.hurtTime = host.hurtTime;
        s.setRemainingFireTicks(host.getRemainingFireTicks());
        LAST_DAMAGE_SOURCE.set(s, (DamageSource) LAST_DAMAGE_SOURCE.get(host));
        LAST_DAMAGE_STAMP.set(s, (long) LAST_DAMAGE_STAMP.get(host));
        LAST_HURT_BY_MOB.set(s, (EntityReference) LAST_HURT_BY_MOB.get(host));
        LAST_HURT_BY_MOB_TIME.set(s, (int) LAST_HURT_BY_MOB_TIME.get(host));
        UPDATE_FLUIDS.invoke(s);
        s.checkDespawn(); // vanilla's despawn check, as the world runs it before each mob's tick (idle time near players)
        if (s.isRemoved()) { // vanilla removed it (a monster's brain in peaceful): the mannequin stands as a plain one
            host.broken = true;
            return;
        }
        SERVER_AI_STEP.invoke(s);
        // out: what vanilla's controls decided becomes the mannequin's own input
        host.xxa = s.xxa;
        host.zza = s.zza;
        host.setJumping(s.isJumping());
        host.setSpeed(s.getSpeed());
        host.setYRot(s.getYRot());
        host.setXRot(s.getXRot());
        host.setYHeadRot(s.getYHeadRot());
    }

    private static void problem(String kind, Throwable t) {
        Throwable cause = t.getCause() != null && t instanceof java.lang.reflect.InvocationTargetException ? t.getCause() : t;
        SavedData.Reporter r = reporter;
        // FORMAT: a kind's brain failed while running
        String message = kind + ": its brain failed and is off for this entity until the next reload: " + cause;
        if (r != null) r.report("error", "", WHAT, message);
        else SilentErrors.drop(cause);
    }

    // ---- vanilla's protected parts, reached once ----

    private static final MethodHandle SERVER_AI_STEP, UPDATE_FLUIDS, REGISTER_GOALS, CREATE_NAVIGATION, TICK_HEAD_TURN;
    private static final VarHandle FIRST_TICK, LAST_DAMAGE_SOURCE, LAST_DAMAGE_STAMP,
            LAST_HURT_BY_MOB, LAST_HURT_BY_MOB_TIME, NAVIGATION, MALUS, GOAL_SELECTOR, TARGET_SELECTOR,
            REQUIRED_PATH_LENGTH;

    static {
        try {
            MethodHandles.Lookup me = MethodHandles.lookup();
            MethodHandles.Lookup entity = MethodHandles.privateLookupIn(Entity.class, me);
            MethodHandles.Lookup living = MethodHandles.privateLookupIn(LivingEntity.class, me);
            MethodHandles.Lookup mob = MethodHandles.privateLookupIn(Mob.class, me);
            SERVER_AI_STEP = mob.findVirtual(Mob.class, "serverAiStep", MethodType.methodType(void.class));
            UPDATE_FLUIDS = entity.findVirtual(Entity.class, "updateFluidInteraction", MethodType.methodType(boolean.class));
            REGISTER_GOALS = mob.findVirtual(Mob.class, "registerGoals", MethodType.methodType(void.class));
            CREATE_NAVIGATION = mob.findVirtual(Mob.class, "createNavigation", MethodType.methodType(PathNavigation.class, Level.class));
            TICK_HEAD_TURN = mob.findVirtual(Mob.class, "tickHeadTurn", MethodType.methodType(void.class, float.class));
            FIRST_TICK = entity.findVarHandle(Entity.class, "firstTick", boolean.class);
            LAST_DAMAGE_SOURCE = living.findVarHandle(LivingEntity.class, "lastDamageSource", DamageSource.class);
            LAST_DAMAGE_STAMP = living.findVarHandle(LivingEntity.class, "lastDamageStamp", long.class);
            LAST_HURT_BY_MOB = living.findVarHandle(LivingEntity.class, "lastHurtByMob", EntityReference.class);
            LAST_HURT_BY_MOB_TIME = living.findVarHandle(LivingEntity.class, "lastHurtByMobTimestamp", int.class);
            NAVIGATION = mob.findVarHandle(Mob.class, "navigation", PathNavigation.class);
            MALUS = mob.findVarHandle(Mob.class, "pathfindingMalus", Map.class);
            GOAL_SELECTOR = mob.findVarHandle(Mob.class, "goalSelector", GoalSelector.class);
            TARGET_SELECTOR = mob.findVarHandle(Mob.class, "targetSelector", GoalSelector.class);
            REQUIRED_PATH_LENGTH = MethodHandles.privateLookupIn(PathNavigation.class, me)
                    .findVarHandle(PathNavigation.class, "requiredPathLength", float.class);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Lullaby bug: vanilla renamed a part register_entity{ } uses: " + e.getMessage(), e);
        }
    }

    static GoalSelector goalSelector(Mob mob) {
        return (GoalSelector) GOAL_SELECTOR.get(mob);
    }

    static GoalSelector targetSelector(Mob mob) {
        return (GoalSelector) TARGET_SELECTOR.get(mob);
    }

    @SuppressWarnings("unchecked")
    private static Map<PathType, Float> malusOf(Mob mob) {
        return (Map<PathType, Float>) MALUS.get(mob);
    }
}
