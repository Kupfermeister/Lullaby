package io.github.kupfermeister.lullaby.nms;

import io.github.kupfermeister.lullaby.debug.Profiler;
import io.github.kupfermeister.lullaby.debug.SilentErrors;
import io.netty.channel.Channel;
import io.netty.channel.ChannelDuplexHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelPipeline;
import io.netty.channel.ChannelPromise;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import net.minecraft.core.BlockPos;
import net.minecraft.network.HandlerNames;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundBlockDestructionPacket;
import net.minecraft.network.protocol.game.ClientboundBlockUpdatePacket;
import net.minecraft.network.protocol.game.ClientboundBundlePacket;
import net.minecraft.network.protocol.game.ClientboundLevelEventPacket;
import net.minecraft.network.protocol.game.ClientboundRespawnPacket;
import net.minecraft.network.protocol.game.ClientboundUpdateAttributesPacket;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import net.minecraft.network.protocol.game.ServerboundPlayerActionPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.ServerPlayerGameMode;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffectUtil;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.ai.attributes.AttributeInstance;
import net.minecraft.world.entity.ai.attributes.AttributeModifier;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import org.bukkit.Bukkit;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockDamageEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.plugin.Plugin;

/**
 * Server-side mining (config {@code custom_hardness}). A game works out mining speed from its own copy of the
 * {@code minecraft:block_break_speed} attribute and the block it is shown, and breaks blocks by itself; for blocks
 * whose appearance mines differently that would be wrong. With the config on, every game's copy of the attribute is
 * always 0 ("can't mine"), so no game ever breaks a block by itself and the server mines everything (creative players
 * excepted: their game breaks at once by itself). A lagging player then breaks late, never wrongly.
 *
 * <p>Only the game is told 0: the server's own attribute never changes. <b>The server mines</b> as vanilla's server
 * does: it already follows the mining from "start digging" on and sends the hit events; it only waits for the game's
 * "done", which never comes at 0. So every tick, for each player mining a block the server mines, the progress is
 * the world's {@code mining_speed} × ticks ({@link #progress}: Java hands it vanilla's real values, the tool speed,
 * attributes, effect levels, the hardness; the formula itself lives only in Lua: register_world{ mining_speed = },
 * else vanilla's written out in worlds.lua, jft's yes 2026-11-29), the player gets vanilla's crack stage packets,
 * other players vanilla's
 * {@code destroyBlockProgress} with that stage (vanilla's own ones carry its own formula's stage: the hook puts this
 * one in), and at 1 vanilla breaks the block (events, drops, tool damage as always). Vanilla sends the break event
 * (2001) to everyone but the breaker, whose game normally plays it itself; here the breaker gets vanilla's same packet.
 *
 * <p>Threads: the hook reads packets on its player's Netty thread (it reads blocks from loaded chunks without loading
 * anything); the mining tick and the break event run on the main thread and hand the hook its work through its
 * channel's thread.
 */
public final class BreakSpeed {

    private static final String NAME = "lullaby_break_speed"; // the hook's name in a player's network pipeline
    private static final long NONE = Long.MIN_VALUE; // no block (BlockPos.asLong never gives it for a real position)
    private static final Listener JOINS = new Listener() { };
    private static boolean on;

    /** Config custom_hardness is on at this load. */
    public static boolean on() {
        return on;
    }

    private BreakSpeed() {
    }

    // vanilla's mining state in ServerPlayerGameMode (private fields; read every tick for players mining)
    private static final Field DESTROYING = field("isDestroyingBlock"), POS = field("destroyPos"), START = field("destroyProgressStart"),
            TICKS = field("gameTicks"), DIRECTION = field("destroyDirection");

    private static Field field(String name) {
        try {
            Field f = ServerPlayerGameMode.class.getDeclaredField(name);
            f.setAccessible(true);
            return f;
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Lullaby bug: vanilla's mining field " + name + " is gone on this version", e);
        }
    }

    /** Config {@code custom_hardness}. Main thread; the same value again changes nothing. */
    public static void configure(Plugin plugin, boolean turnOn) {
        if (turnOn == on) return;
        stop();
        if (!turnOn) return;
        on = true;
        Bukkit.getPluginManager().registerEvent(PlayerJoinEvent.class, JOINS, EventPriority.LOWEST, (listener, e) -> {
            if (e instanceof PlayerJoinEvent join) hook(((org.bukkit.craftbukkit.entity.CraftPlayer) join.getPlayer()).getHandle());
        }, plugin);
        // Vanilla decides at the first hit whether a block breaks at once, with its own formula. Here that decision
        // uses the world's mining_speed: at once -> vanilla's insta break; not at once although vanilla would ->
        // vanilla's start is stopped and its mining fields set as vanilla sets them, so the tick below mines it.
        Bukkit.getPluginManager().registerEvent(BlockDamageEvent.class, JOINS, EventPriority.LOWEST, (listener, e) -> {
            if (!(e instanceof BlockDamageEvent b)) return;
            ServerPlayer player = ((org.bukkit.craftbukkit.entity.CraftPlayer) b.getPlayer()).getHandle();
            if (player.getAbilities().instabuild) return; // creative: the game breaks at once by itself
            BlockPos pos = new BlockPos(b.getBlock().getX(), b.getBlock().getY(), b.getBlock().getZ());
            BlockState state = player.level().getBlockState(pos);
            boolean atOnce = progress(state, player, pos) >= 1.0F;
            if (atOnce || !b.getInstaBreak()) {
                b.setInstaBreak(atOnce);
                return;
            }
            b.setCancelled(true);
            try {
                DESTROYING.setBoolean(player.gameMode, true);
                POS.set(player.gameMode, pos);
                DIRECTION.set(player.gameMode, net.minecraft.core.Direction.valueOf(b.getBlockFace().name()));
            } catch (IllegalAccessException ex) {
                throw new IllegalStateException(ex);
            }
        }, plugin);
        // A break the game didn't do itself: vanilla sends the break effects to everyone but the breaker.
        Bukkit.getPluginManager().registerEvent(BlockBreakEvent.class, JOINS, EventPriority.MONITOR, (listener, e) -> {
            if (!(e instanceof BlockBreakEvent b)) return;
            ServerPlayer player = ((org.bukkit.craftbukkit.entity.CraftPlayer) b.getPlayer()).getHandle();
            Channel channel = player.connection.connection.channel;
            if (channel == null) return;
            ChannelHandlerContext ctx = channel.pipeline().context(NAME);
            if (ctx == null) return;
            BlockPos pos = new BlockPos(b.getBlock().getX(), b.getBlock().getY(), b.getBlock().getZ());
            int state = net.minecraft.world.level.block.Block.getId(player.level().getBlockState(pos));
            channel.eventLoop().execute(() -> ((Hook) ctx.handler()).broken(ctx, pos, state));
        }, plugin, true);
        for (ServerPlayer player : MinecraftServer.getServer().getPlayerList().getPlayers()) hook(player);
    }

    /** Turns it off (config false, plugin stops): every hook leaves and every game gets its real value back. */
    public static void stop() {
        if (!on) return;
        on = false;
        HandlerList.unregisterAll(JOINS);
        STAGES.clear();
        MINING.clear();
        for (ServerPlayer player : MinecraftServer.getServer().getPlayerList().getPlayers()) {
            Channel channel = player.connection.connection.channel;
            if (channel == null) continue;
            try {
                channel.pipeline().remove(NAME);
            } catch (NoSuchElementException ignored) {
                SilentErrors.drop(ignored);
                continue; // never hooked or already closed
            }
            AttributeInstance real = player.getAttribute(Attributes.BLOCK_BREAK_SPEED);
            if (real != null) channel.writeAndFlush(new ClientboundUpdateAttributesPacket(player.getId(), List.of(real)));
        }
    }

    private static void hook(ServerPlayer player) {
        Channel channel = player.connection.connection.channel;
        if (channel == null) return; // a player without a real connection (some plugins make such players)
        ChannelPipeline pipeline = channel.pipeline();
        if (pipeline.get(NAME) != null || pipeline.get(HandlerNames.PACKET_HANDLER) == null) return;
        AttributeInstance real = player.getAttribute(Attributes.BLOCK_BREAK_SPEED);
        if (real == null) return;
        Hook hook = new Hook(player, copy(real.getBaseValue(), real.getModifiers()));
        try {
            pipeline.addBefore(HandlerNames.PACKET_HANDLER, NAME, hook);
        } catch (NoSuchElementException | IllegalArgumentException ignored) {
            SilentErrors.drop(ignored);
            return; // the connection closed in between
        }
        channel.eventLoop().execute(() -> {
            ChannelHandlerContext ctx = pipeline.context(NAME);
            if (ctx != null) hook.set(ctx, true);
        });
    }

    // ---- the server's mining (main thread, every tick) ------------------------------------------------------------

    /** Per player mining a server-mined block: the crack stage it was sent last (-1: none) and where. */
    private static final Map<ServerPlayer, long[]> MINING = new IdentityHashMap<>();

    /**
     * Breaker entity number → the crack stage the server works out: vanilla's own crack packets to the other players
     * carry its own formula's stage, so the hook below sets their stage field to this one. Read on Netty's threads.
     */
    private static final Map<Integer, Integer> STAGES = new java.util.concurrent.ConcurrentHashMap<>();

    // ---- the world's mining_speed -------------------------------------------------------------------------------

    /**
     * What a world's {@code mining_speed} gets: vanilla's own values for this player and block, each read where
     * vanilla's Player.getDestroySpeed and BlockBehaviour.getDestroyProgress read it. hardness: the world's own
     * (register_world{ blocks = }) or the block's; haste and miningFatigue: effect levels (amplifier + 1, 0: none;
     * haste is vanilla's "dig speed", the stronger of Haste and Conduit Power).
     */
    public record Mining(ServerPlayer player, BlockPos pos, BlockState state, float hardness, float toolSpeed,
                         boolean correctToolForDrops, double miningEfficiency, int haste, int miningFatigue,
                         double blockBreakSpeed, double submergedMiningSpeed, boolean eyesInWater, boolean onGround) {
    }

    /** Runs the world's mining_speed (the Engine, for its whole life): progress per tick, 0 or more. */
    public interface Formula {
        double progress(Mining m);
    }

    private static Formula formula = m -> 0; // main thread; set once by the Engine

    public static void formula(Formula f) {
        formula = f;
    }

    /** Mining progress per tick for this player on this block: the world's mining_speed. Main thread. */
    static float progress(BlockState state, ServerPlayer player, BlockPos pos) {
        MobEffectInstance fatigue = player.getEffect(MobEffects.MINING_FATIGUE);
        Mining m = new Mining(player, pos, state, CustomBlocks.hardness(state, player, pos),
                player.getInventory().getSelectedItem().getDestroySpeed(state), player.hasCorrectToolForDrops(state),
                player.getAttributeValue(Attributes.MINING_EFFICIENCY),
                MobEffectUtil.hasDigSpeed(player) ? MobEffectUtil.getDigSpeedAmplification(player) + 1 : 0,
                fatigue == null ? 0 : fatigue.getAmplifier() + 1,
                player.getAttributeValue(Attributes.BLOCK_BREAK_SPEED),
                player.getAttributeValue(Attributes.SUBMERGED_MINING_SPEED),
                player.isEyeInFluid(FluidTags.WATER), player.onGround());
        return (float) formula.progress(m);
    }

    /** Called every tick (Lullaby's tick job). Costs a few field reads per online player while it is on. */
    public static void tick() {
        if (!on) return;
        for (ServerPlayer player : MinecraftServer.getServer().getPlayerList().getPlayers()) {
            ServerPlayerGameMode mode = player.gameMode;
            try {
                long[] last = MINING.get(player);
                boolean destroying = DESTROYING.getBoolean(mode);
                BlockPos pos = (BlockPos) POS.get(mode);
                BlockState state = destroying ? player.level().getBlockStateIfLoaded(pos) : null;
                if (state == null || player.getAbilities().instabuild) {
                    STAGES.remove(player.getId());
                    if (last != null) {
                        player.connection.send(new ClientboundBlockDestructionPacket(crackId(player), BlockPos.of(last[1]), -1));
                        MINING.remove(player);
                    }
                    continue;
                }
                int ticks = TICKS.getInt(mode) - START.getInt(mode);
                float progress = progress(state, player, pos) * (ticks + 1);
                if (progress >= 1.0F) {
                    DESTROYING.setBoolean(mode, false);
                    STAGES.remove(player.getId());
                    player.connection.send(new ClientboundBlockDestructionPacket(crackId(player), pos, -1));
                    player.level().destroyBlockProgress(player.getId(), pos, -1); // as vanilla's "done" does
                    MINING.remove(player);
                    pause(player);
                    if (!mode.destroyBlock(pos)) player.connection.send(new ClientboundBlockUpdatePacket(pos, player.level().getBlockState(pos)));
                    continue;
                }
                // other players: vanilla's server stage ((int) (progress × 10), 0 even at no progress), sent by
                // vanilla's own destroyBlockProgress when it changes; the breaker: the stage the game shows for its own
                // mining (MultiPlayerGameMode.getDestroyStage: none while the progress is 0, as on a block that never
                // breaks)
                int stage = Math.min(9, (int) (progress * 10.0F));
                Integer before = STAGES.put(player.getId(), stage);
                if (before == null || before != stage) player.level().destroyBlockProgress(player.getId(), pos, stage);
                if (progress <= 0.0F) stage = -1;
                if (last == null ? stage >= 0 : last[0] != stage || last[1] != pos.asLong()) {
                    player.connection.send(new ClientboundBlockDestructionPacket(crackId(player), pos, stage));
                    MINING.put(player, new long[] {stage, pos.asLong()});
                }
            } catch (IllegalAccessException e) {
                throw new IllegalStateException(e);
            }
        }
        MINING.keySet().removeIf(p -> {
            if (p.hasDisconnected()) STAGES.remove(p.getId());
            return p.hasDisconnected();
        });
    }

    /**
     * The server finished mining a block for this player. A game that finishes a block itself waits 5 ticks before it
     * starts the next one (MultiPlayerGameMode: destroyDelay = 5, its start comes on the 6th tick); a game at 0 never
     * finishes one, so it would start the next block at once. Its next start is held back until then (the hook).
     */
    private static void pause(ServerPlayer player) {
        Channel channel = player.connection.connection.channel;
        ChannelHandlerContext ctx = channel == null ? null : channel.pipeline().context(NAME);
        if (ctx == null) return;
        long until = System.nanoTime() + PAUSE_NANOS;
        channel.eventLoop().execute(() -> ((Hook) ctx.handler()).pausedUntil = until);
    }

    /** Vanilla's 5 ticks of destroyDelay plus the tick of the start itself, at 20 ticks a second. */
    private static final long PAUSE_NANOS = 6 * 50_000_000L;

    /**
     * The crack overlay's number for the breaker's own game: not their entity number, which their game uses for its
     * own (empty, at 0) progress and would overwrite.
     */
    private static int crackId(ServerPlayer player) {
        return Integer.MIN_VALUE + player.getId();
    }

    // ---- the hook ---------------------------------------------------------------------------------------------

    /** A standalone copy of the attribute (not the player's own), for building packets on Netty's thread. */
    private static AttributeInstance copy(double base, Iterable<AttributeModifier> modifiers) {
        AttributeInstance a = new AttributeInstance(Attributes.BLOCK_BREAK_SPEED, x -> { });
        a.setBaseValue(base);
        for (AttributeModifier m : modifiers) a.addTransientModifier(m);
        return a;
    }

    private static AttributeInstance copy(ClientboundUpdateAttributesPacket.AttributeSnapshot s) {
        AttributeInstance a = new AttributeInstance(s.attribute(), x -> { });
        a.setBaseValue(s.base());
        for (AttributeModifier m : s.modifiers()) a.addTransientModifier(m);
        return a;
    }

    private static final Profiler.Entry PROFILE_HOOK = Profiler.entry("packets: server-side mining (break speed)", Profiler.Where.NETWORK);

    private static final class Hook extends ChannelDuplexHandler {
        private final ServerPlayer player;
        private final int id; // the player's entity number (stays the same on respawn)
        private AttributeInstance real; // the player's real value, as the server last sent it
        private boolean held; // the game has 0 right now
        /** The block being hit (packed position) or NONE; and whether the game had 0 then (so it can't break it itself). */
        private long started = NONE;
        private boolean startedHeld;
        /** After a block the server mined: starts before this time (System.nanoTime) wait, as the game's own pause. */
        long pausedUntil;
        /** The start waiting for the pause to end, or null. */
        private ServerboundPlayerActionPacket waiting;

        Hook(ServerPlayer player, AttributeInstance real) {
            this.player = player;
            this.id = player.getId();
            this.real = real;
        }

        private void set(ChannelHandlerContext ctx, boolean hold) {
            if (hold == held) return;
            held = hold;
            ctx.writeAndFlush(new ClientboundUpdateAttributesPacket(id, List.of(hold ? copy(0, List.of()) : real)));
        }

        /**
         * The server broke a block for this player (sent from the main thread's break event). If no "done" came from
         * the game (it had 0, or the server broke it at once), the game played no break effects: they come from here.
         */
        void broken(ChannelHandlerContext ctx, BlockPos pos, int state) {
            if (started != pos.asLong()) return;
            started = NONE;
            if (startedHeld) ctx.writeAndFlush(new ClientboundLevelEventPacket(2001, pos, state, false));
        }

        @Override
        public void channelRead(ChannelHandlerContext ctx, Object msg) throws Exception {
            if (msg instanceof ServerboundPlayerActionPacket a) {
                if (a.getAction() == ServerboundPlayerActionPacket.Action.START_DESTROY_BLOCK && !player.getAbilities().instabuild) {
                    long wait = pausedUntil - System.nanoTime();
                    if (wait > 0) {
                        // the game's own pause after a finished block: the start arrives when it would have been sent
                        boolean first = waiting == null;
                        waiting = a;
                        if (first) ctx.executor().schedule(() -> {
                            ServerboundPlayerActionPacket start = waiting;
                            waiting = null;
                            if (start != null) {
                                started = start.getPos().asLong();
                                startedHeld = !player.getAbilities().instabuild;
                                ctx.fireChannelRead(start);
                            }
                        }, wait, java.util.concurrent.TimeUnit.NANOSECONDS);
                        return;
                    }
                } else if (waiting != null && a.getAction() == ServerboundPlayerActionPacket.Action.ABORT_DESTROY_BLOCK
                        && a.getPos().equals(waiting.getPos())) {
                    waiting = null; // given up before it started: the server never sees either
                    return;
                }
                switch (a.getAction()) {
                    case START_DESTROY_BLOCK -> {
                        started = a.getPos().asLong();
                        // the game is at 0: it never breaks anything itself, except in creative (at once, with its
                        // own effects)
                        startedHeld = !player.getAbilities().instabuild;
                    }
                    case ABORT_DESTROY_BLOCK, STOP_DESTROY_BLOCK -> started = NONE;
                    default -> { }
                }
            }
            super.channelRead(ctx, msg);
        }

        @Override
        public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) throws Exception {
            long t = Profiler.start();
            if (msg instanceof ClientboundUpdateAttributesPacket p && p.getEntityId() == id) {
                msg = rewrite(p);
            } else if (msg instanceof ClientboundBlockDestructionPacket d) {
                msg = stage(d);
            } else if (msg instanceof ClientboundBundlePacket bundle) {
                List<Packet<? super ClientGamePacketListener>> out = new ArrayList<>();
                boolean changed = false;
                for (Packet<? super ClientGamePacketListener> sub : bundle.subPackets()) {
                    Packet<? super ClientGamePacketListener> r = sub;
                    if (sub instanceof ClientboundUpdateAttributesPacket p && p.getEntityId() == id) r = rewrite(p);
                    else if (sub instanceof ClientboundBlockDestructionPacket d) r = stage(d);
                    changed |= r != sub;
                    out.add(r);
                }
                if (changed) msg = new ClientboundBundlePacket(out);
            }
            Profiler.stop(PROFILE_HOOK, t);
            super.write(ctx, msg, promise);
            if (msg instanceof ClientboundRespawnPacket && held) {
                ctx.write(new ClientboundUpdateAttributesPacket(id, List.of(copy(0, List.of()))));
            }
        }

        /**
         * Another player's crack stage: vanilla's own packet carries its own formula's stage, so the server's stage
         * (the world's mining_speed) goes into that field.
         */
        private static ClientboundBlockDestructionPacket stage(ClientboundBlockDestructionPacket d) {
            Integer s = d.getProgress() >= 0 ? STAGES.get(d.getId()) : null;
            return s == null || s == d.getProgress() ? d : new ClientboundBlockDestructionPacket(d.getId(), d.getPos(), s);
        }

        /** Remembers the real value the server sends; while held, the game gets 0 instead. */
        private ClientboundUpdateAttributesPacket rewrite(ClientboundUpdateAttributesPacket p) {
            List<AttributeInstance> values = new ArrayList<>();
            boolean found = false;
            for (ClientboundUpdateAttributesPacket.AttributeSnapshot s : p.getValues()) {
                if (s.attribute().equals(Attributes.BLOCK_BREAK_SPEED)) {
                    found = true;
                    real = copy(s);
                    values.add(held ? copy(0, List.of()) : real);
                } else {
                    values.add(copy(s));
                }
            }
            return found && held ? new ClientboundUpdateAttributesPacket(id, values) : p;
        }
    }
}
