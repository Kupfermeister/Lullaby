package io.github.kupfermeister.lullaby.nms;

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
import net.minecraft.world.entity.ai.attributes.AttributeInstance;
import net.minecraft.world.entity.ai.attributes.AttributeModifier;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import org.bukkit.Bukkit;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.plugin.Plugin;

/**
 * Server-side mining (config {@code custom_hardness}) for blocks the players' games would mine wrongly: where a
 * block's appearance has another hardness, tool, sound or particles than the block really has
 * ({@link CustomBlocks#serverMined}). A game works out mining speed and makes its own break effects from its own copy
 * of the {@code minecraft:block_break_speed} attribute and the block it is shown, so for these blocks it must not mine
 * at all, and the server does it the vanilla way.
 *
 * <ul>
 * <li><b>The game's break speed.</b> While the player looks at such a block, the game's copy of the attribute is 0
 * ("can't mine"); looking at any other block gives the real value back, so every other block is mined exactly as in
 * vanilla. Where the player looks is worked out from their movement packets (vanilla's own block hit test: the
 * block shapes along the look, up to their block reach), so the value is right before they click. Only the game is
 * told this: the server's own attribute never changes.</li>
 * <li><b>The server mines.</b> Vanilla's server already follows the mining (from "start digging" on) and sends the
 * hit effects; it only waits for the game's "done", which never comes at 0. So every tick, for each player mining such
 * a block, the progress is worked out as vanilla's server does (getDestroyProgress × ticks, the real hardness, tool,
 * effects, enchantments; hardness 0 breaks at once, -1 never), the player gets vanilla's crack stages (other players
 * already get them from vanilla), and at 1 vanilla breaks the block (events, drops, tool damage as always).</li>
 * <li><b>Break effects.</b> Vanilla sends them to everyone but the breaker (whose game normally plays them), so the
 * breaker gets them here; {@link CustomBlocks} rebuilds them from the real block.</li>
 * </ul>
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

    /** Config custom_hardness as set at this load. */
    public static boolean on() {
        return on;
    }

    private BreakSpeed() {
    }

    // vanilla's mining state in ServerPlayerGameMode (private fields; read every tick for players mining)
    private static final Field DESTROYING = field("isDestroyingBlock"), POS = field("destroyPos"), START = field("destroyProgressStart"),
            TICKS = field("gameTicks");

    private static Field field(String name) {
        try {
            Field f = ServerPlayerGameMode.class.getDeclaredField(name);
            f.setAccessible(true);
            return f;
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Lullaby bug: vanilla's mining field " + name + " is gone on this version", e);
        }
    }

    /** Config {@code custom_hardness}: turns it on or off. Main thread; calling it again changes nothing. */
    public static void configure(Plugin plugin, boolean enable) {
        if (enable == on) return;
        if (!enable) {
            stop();
            return;
        }
        on = true;
        Bukkit.getPluginManager().registerEvent(PlayerJoinEvent.class, JOINS, EventPriority.LOWEST, (listener, e) -> {
            if (e instanceof PlayerJoinEvent join) hook(((org.bukkit.craftbukkit.entity.CraftPlayer) join.getPlayer()).getHandle());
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
        MINING.clear();
        for (ServerPlayer player : MinecraftServer.getServer().getPlayerList().getPlayers()) {
            Channel channel = player.connection.connection.channel;
            if (channel == null) continue;
            try {
                channel.pipeline().remove(NAME);
            } catch (NoSuchElementException ignored) {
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
        try {
            pipeline.addBefore(HandlerNames.PACKET_HANDLER, NAME, new Hook(player, copy(real.getBaseValue(), real.getModifiers())));
        } catch (NoSuchElementException | IllegalArgumentException ignored) {
            // the connection closed in between
        }
    }

    // ---- the server's mining (main thread, every tick) ------------------------------------------------------------

    /** Per player mining a server-mined block: the crack stage it was sent last (-1: none) and where. */
    private static final Map<ServerPlayer, long[]> MINING = new IdentityHashMap<>();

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
                if (state == null || !CustomBlocks.serverMined(state) || player.getAbilities().instabuild) {
                    if (last != null) {
                        player.connection.send(new ClientboundBlockDestructionPacket(crackId(player), BlockPos.of(last[1]), -1));
                        MINING.remove(player);
                    }
                    continue;
                }
                int ticks = TICKS.getInt(mode) - START.getInt(mode);
                float progress = state.getDestroyProgress(player, player.level(), pos) * (ticks + 1);
                if (progress >= 1.0F) {
                    DESTROYING.setBoolean(mode, false);
                    player.connection.send(new ClientboundBlockDestructionPacket(crackId(player), pos, -1));
                    MINING.remove(player);
                    if (!mode.destroyBlock(pos)) player.connection.send(new ClientboundBlockUpdatePacket(pos, player.level().getBlockState(pos)));
                    continue;
                }
                int stage = Math.min(9, (int) (progress * 10.0F));
                if (last == null || last[0] != stage || last[1] != pos.asLong()) {
                    player.connection.send(new ClientboundBlockDestructionPacket(crackId(player), pos, stage));
                    MINING.put(player, new long[] {stage, pos.asLong()});
                }
            } catch (IllegalAccessException e) {
                throw new IllegalStateException(e);
            }
        }
        MINING.keySet().removeIf(ServerPlayer::hasDisconnected);
    }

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

    private static final class Hook extends ChannelDuplexHandler {
        private final ServerPlayer player;
        private final int id; // the player's entity number (stays the same on respawn)
        private AttributeInstance real; // the player's real value, as the server last sent it
        private boolean held; // the game has 0 right now
        /** The block being hit (packed position) or NONE; and whether the game had 0 then (so it can't break it itself). */
        private long started = NONE;
        private boolean startedHeld;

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
            switch (msg) {
                case ServerboundMovePlayerPacket mv when mv.hasRotation() -> {
                    BlockState aimed = aim(mv.getX(player.getX()), mv.getY(player.getY()), mv.getZ(player.getZ()), mv.getYRot(0), mv.getXRot(0));
                    set(ctx, aimed != null && CustomBlocks.serverMined(aimed) && !player.getAbilities().instabuild);
                }
                case ServerboundPlayerActionPacket a when a.getAction() == ServerboundPlayerActionPacket.Action.START_DESTROY_BLOCK -> {
                    started = a.getPos().asLong();
                    BlockState state = stateAt(a.getPos());
                    if (player.getAbilities().instabuild || state == null) {
                        startedHeld = false; // creative breaks at once in the game itself, with its own effects
                    } else if (CustomBlocks.serverMined(state)) {
                        set(ctx, true); // normally already 0 from the look; if the click was faster, from now on
                        startedHeld = true;
                    } else if (held && state.getDestroyProgress(player, chunkAt(a.getPos()), a.getPos()) >= 1.0F) {
                        startedHeld = true; // the server breaks it on this packet; the game, at 0, can't: effects come once
                    } else {
                        startedHeld = false;
                        set(ctx, false);
                    }
                }
                case ServerboundPlayerActionPacket a when a.getAction() == ServerboundPlayerActionPacket.Action.ABORT_DESTROY_BLOCK
                        || a.getAction() == ServerboundPlayerActionPacket.Action.STOP_DESTROY_BLOCK -> started = NONE;
                default -> { }
            }
            super.channelRead(ctx, msg);
        }

        private LevelChunk chunkAt(BlockPos pos) {
            return player.level().getChunkIfLoaded(pos.getX() >> 4, pos.getZ() >> 4);
        }

        private BlockState stateAt(BlockPos pos) {
            LevelChunk chunk = chunkAt(pos);
            return chunk == null ? null : chunk.getBlockState(pos);
        }

        /**
         * The block the player looks at from (x, y, z) with these angles: vanilla's block hit test (each block's
         * outline shape along the look, up to the player's block reach), on loaded chunks only. Null: none.
         */
        private BlockState aim(double x, double y, double z, float yRot, float xRot) {
            Vec3 eye = new Vec3(x, y + player.getEyeHeight(), z);
            Vec3 end = eye.add(Vec3.directionFromRotation(xRot, yRot).scale(player.blockInteractionRange()));
            return BlockGetter.traverseBlocks(eye, end, this, (h, pos) -> {
                BlockState s = h.stateAt(pos);
                if (s == null) return null;
                BlockHitResult hit = s.getShape(EmptyBlockGetter.INSTANCE, pos).clip(eye, end, pos);
                return hit != null ? s : null;
            }, h -> null);
        }

        @Override
        public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) throws Exception {
            if (msg instanceof ClientboundUpdateAttributesPacket p && p.getEntityId() == id) {
                msg = rewrite(p);
            } else if (msg instanceof ClientboundBundlePacket bundle) {
                List<Packet<? super ClientGamePacketListener>> out = new ArrayList<>();
                boolean changed = false;
                for (Packet<? super ClientGamePacketListener> sub : bundle.subPackets()) {
                    if (sub instanceof ClientboundUpdateAttributesPacket p && p.getEntityId() == id) {
                        Packet<? super ClientGamePacketListener> r = rewrite(p);
                        changed |= r != p;
                        out.add(r);
                    } else {
                        out.add(sub);
                    }
                }
                if (changed) msg = new ClientboundBundlePacket(out);
            }
            super.write(ctx, msg, promise);
            if (msg instanceof ClientboundRespawnPacket && held) {
                ctx.write(new ClientboundUpdateAttributesPacket(id, List.of(copy(0, List.of()))));
            }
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
