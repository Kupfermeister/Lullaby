package io.github.kupfermeister.lullaby.nms;

import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.IntFunction;
import net.minecraft.core.BlockPos;
import net.minecraft.network.syncher.SynchedEntityData;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Property;

/**
 * Changed named entities of blocks ({@code modify_entity{ }} on a block_part). The entities register_block{ } shows at
 * each block exist only in the players' games, and so does a change (jft 2026-11-28: they are for animations): it goes
 * to the games that show the block right now, as vanilla's entity data packet, and nothing is kept on the server or
 * saved. A game that shows the block again (rejoin, chunk sent again, the block changed, restart) gets it as
 * register_block{ } gives it.
 *
 * <p>Each player's hook (CustomBlocks.ClientHook) remembers what its game was told, per block and part, while the
 * game shows that entity, so a second change builds on the first (glowing, then a scale: both stay).
 *
 * <p>Threads: changes on the main thread; the hooks send them on Netty's threads.
 */
public final class BlockParts {

    private BlockParts() {
    }

    /** One game's part after a change: the values to remember (null: as register_block{ } gives it) and every value to send. */
    record Result(List<SynchedEntityData.DataValue<?>> keep, List<SynchedEntityData.DataValue<?>> all) {
    }

    /**
     * modify_entity{ } on a block_part: changes one named part of the block at x, y, z with entity fields (as modify_entity{ }),
     * or puts it back as register_block{ } gave it (reset = true), in every game that shows it now. False: chunk not
     * loaded, or the block there has no part of that name. Main thread.
     */
    public static boolean modify(Object worldKey, int x, int y, int z, String name, Object wire, IntFunction<Object> slots) {
        @SuppressWarnings("unchecked")
        ServerLevel level = MinecraftServer.getServer().getLevel((ResourceKey<Level>) worldKey);
        BlockPos pos = new BlockPos(x, y, z);
        BlockState state = level == null ? null : level.getBlockStateIfLoaded(pos);
        CustomBlocks.Placed part = state == null ? null : CustomBlocks.part(state, name);
        if (part == null) {
            // nothing to check the fields against: which fields an entity takes depends on its type
            return false;
        }
        // checked once, before any game gets anything (also when no one sees the block)
        Result fromRegistered = apply(level, part, part.data(), wire, slots);
        // each game builds on what it was told; games told the same share one result
        Map<List<SynchedEntityData.DataValue<?>>, Result> byBase = new IdentityHashMap<>();
        CustomBlocks.changePart(level, pos, name, base -> base == null ? fromRegistered
                : byBase.computeIfAbsent(base, b -> apply(level, part, b, wire, slots)));
        return true;
    }

    /** The part's values after the change, starting from {@code base} (what a game shows now). */
    private static Result apply(ServerLevel level, CustomBlocks.Placed part, List<SynchedEntityData.DataValue<?>> base, Object wire,
            IntFunction<Object> slots) {
        Fields a = new Fields("modify_entity{}", wire);
        boolean reset = a.bool("reset", false);
        Entity body = Entities.create(part.type(), new Entities.Place(level, 0, 0, 0, 0, 0), "modify_entity{}");
        if (reset) {
            body.getEntityData().assignValues(part.data());
        } else {
            body.getEntityData().assignValues(base);
            for (Runnable change : Entities.prepare(a, body, slots, true, true)) change.run();
        }
        a.done();
        List<SynchedEntityData.DataValue<?>> data = body.getEntityData().getNonDefaultValues();
        return new Result(reset ? null : (data == null ? List.of() : List.copyOf(data)), body.getEntityData().packAll());
    }

    /** The names of the block's named parts there; null if its chunk isn't loaded. Main thread. */
    public static List<String> names(Object worldKey, int x, int y, int z) {
        @SuppressWarnings("unchecked")
        ServerLevel level = MinecraftServer.getServer().getLevel((ResourceKey<Level>) worldKey);
        BlockState state = level == null ? null : level.getBlockStateIfLoaded(new BlockPos(x, y, z));
        return state == null ? null : CustomBlocks.partNames(state);
    }

    /**
     * modify_block{ }: puts the state at x, y, z the way vanilla's /setblock does (SetBlockCommand). physics false:
     * as "/setblock ... strict" (players get it, nothing else reacts: no neighbor or shape updates, no onPlace).
     * physics true: as plain /setblock: the state is first fitted to its neighbors (stairs connect), then the
     * properties the script named ({@code named}: names one per line, "*": all) are put back as given, and the
     * neighbors get vanilla's updates. False: the chunk isn't loaded (nothing loads it). Main thread.
     */
    public static boolean setBlock(Object worldKey, int x, int y, int z, int stateId, boolean physics, String named) {
        @SuppressWarnings("unchecked")
        ServerLevel level = MinecraftServer.getServer().getLevel((ResourceKey<Level>) worldKey);
        BlockPos pos = new BlockPos(x, y, z);
        BlockState old = level == null ? null : level.getBlockStateIfLoaded(pos);
        if (old == null) return false;
        BlockState state = Block.stateById(stateId);
        if (!physics) {
            level.setBlock(pos, state, Block.UPDATE_CLIENTS | Block.UPDATE_SKIP_ALL_SIDEEFFECTS);
            return true;
        }
        BlockState shaped = state;
        if (!named.equals("*")) {
            shaped = Block.updateFromNeighbourShapes(state, level, pos);
            if (shaped.isAir()) shaped = state; // as vanilla's BlockInput.place
            for (String name : named.isEmpty() ? new String[0] : named.split("\n")) {
                Property<?> p = state.getBlock().getStateDefinition().getProperty(name);
                if (p != null && shaped.hasProperty(p)) shaped = copy(shaped, p, state);
            }
        }
        level.setBlock(pos, shaped, Block.UPDATE_CLIENTS | Block.UPDATE_SKIP_BLOCK_ENTITY_SIDEEFFECTS);
        level.updateNeighboursOnBlockSet(pos, old);
        return true;
    }

    private static <T extends Comparable<T>> BlockState copy(BlockState into, Property<T> p, BlockState from) {
        return into.setValue(p, from.getValue(p));
    }
}
