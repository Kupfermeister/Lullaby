package io.github.kupfermeister.lullaby.lua;

import io.github.kupfermeister.lullaby.nms.Codecs;
import io.github.kupfermeister.lullaby.nms.Entities;
import io.github.kupfermeister.lullaby.nms.Nms;
import java.util.List;
import party.iroiro.luajava.Lua;

import static io.github.kupfermeister.lullaby.lua.JavaFunctions.add;
import static io.github.kupfermeister.lullaby.lua.JavaFunctions.addFree;
import static io.github.kupfermeister.lullaby.lua.JavaFunctions.pushOrNil;
import static io.github.kupfermeister.lullaby.lua.JavaFunctions.slot;
import static io.github.kupfermeister.lullaby.lua.LuaText.push;
import static io.github.kupfermeister.lullaby.lua.LuaText.string;

/** The J functions of blocks.lua: world objects, block states, blocks and chunks. */
final class BlockFunctions {

    private BlockFunctions() {
    }

    static void fill(Lua lua, Slots slots) {
        add(lua, "world_id", L -> pushOrNil(L, Nms.worldId(string(L, 1))));
        add(lua, "world_slot", L -> {
            L.push(slots.add(Nms.worldKey(string(L, 1))));
            return 1;
        });
        // register_block{ } while scripts load: id, carrier, appearance (texts, may be empty), file, line, and the
        // block fields as a wire table (or nothing). blocks_declare then applies them all (nms/CustomBlocks.java) and
        // gives back the problems as lines "kind TAB file TAB line TAB message".
        add(lua, "block_decl", L -> {
            Object fields = L.isNil(6) ? null : Wire.read(L.toBuffer(6));
            io.github.kupfermeister.lullaby.nms.CustomBlocks.addDecl(string(L, 1), string(L, 2), string(L, 3), string(L, 4), string(L, 5), fields);
            return 0;
        });
        add(lua, "blocks_declare", L -> {
            push(L, io.github.kupfermeister.lullaby.nms.CustomBlocks.declare(io.github.kupfermeister.lullaby.nms.BreakSpeed.on(), slots::get));
            return 1;
        });
        // Named entities register_block{ } shows at a block (nms/BlockParts.java): world slot, x, y, z. block_parts:
        // their names, one per line (nil: chunk not loaded); block_part_modify: name, the fields as a wire table.
        add(lua, "block_parts", L -> {
            List<String> names = io.github.kupfermeister.lullaby.nms.BlockParts.names(slots.get(slot(L, 1)), (int) L.toInteger(2),
                    (int) L.toInteger(3), (int) L.toInteger(4));
            if (names == null) return 0;
            push(L, String.join("\n", names));
            return 1;
        });
        add(lua, "block_part_modify", L -> {
            L.push(io.github.kupfermeister.lullaby.nms.BlockParts.modify(slots.get(slot(L, 1)), (int) L.toInteger(2), (int) L.toInteger(3),
                    (int) L.toInteger(4), string(L, 5), Wire.read(L.toBuffer(6)), slots::get));
            return 1;
        });
        // modify_block{ }: world slot, x, y, z, state number, physics, the property names the script gave (one per
        // line, "*": all); false: chunk not loaded (nms/BlockParts.java setBlock). block_state_carry: from, to state
        // numbers, gives to with every property of from it also has (Nms.blockStateCarry).
        add(lua, "block_set", L -> {
            L.push(io.github.kupfermeister.lullaby.nms.BlockParts.setBlock(slots.get(slot(L, 1)), (int) L.toInteger(2), (int) L.toInteger(3),
                    (int) L.toInteger(4), (int) L.toInteger(5), L.toBoolean(6), string(L, 7)));
            return 1;
        });
        add(lua, "block_state_carry", L -> {
            L.push(Nms.blockStateCarry((int) L.toInteger(1), (int) L.toInteger(2)));
            return 1;
        });
        // The block fields of a state (nms/BlockFields.java): lines "name TAB kind TAB value"; and their names.
        add(lua, "block_state_fields", L -> {
            push(L, io.github.kupfermeister.lullaby.nms.BlockFields.readAll(net.minecraft.world.level.block.Block.stateById((int) L.toInteger(1))));
            return 1;
        });
        add(lua, "block_field_names", L -> {
            push(L, String.join("\n", io.github.kupfermeister.lullaby.nms.BlockFields.writableNames()) + "\t"
                    + String.join("\n", io.github.kupfermeister.lullaby.nms.BlockFields.readOnlyNames()));
            return 1;
        });
        // Block states travel as vanilla's state numbers (Block.getId); blocks.lua keeps one table per number.
        add(lua, "block_state_parse", L -> {
            L.push(Nms.blockStateParse(string(L, 1)));
            return 1;
        });
        add(lua, "block_state_from_table", L -> {
            L.push(Codecs.blockStateFromTable(Wire.read(L.toBuffer(1)), slots::get));
            return 1;
        });
        add(lua, "block_state_info", L -> {
            push(L, Nms.blockStateInfo((int) L.toInteger(1)));
            return 1;
        });
        add(lua, "block_state_text", L -> {
            push(L, Nms.blockStateText((int) L.toInteger(1)));
            return 1;
        });
        add(lua, "block_state_with", L -> {
            L.push(Nms.blockStateWith((int) L.toInteger(1), string(L, 2)));
            return 1;
        });
        add(lua, "block_state_at", L -> {
            int id = Nms.blockStateAt(slots.get(slot(L, 1)), (int) L.toInteger(2), (int) L.toInteger(3),
                    (int) L.toInteger(4));
            if (id < 0) return 0;
            L.push(id);
            return 1;
        });
        // block_states( ) (nms/SavedBlocks.java): a world slot and a wire list x, y, z, x, y, z, ... -> the result as wire
        // bytes (a state id or false per position) when it is there now, else a job number for saved_blocks_poll
        add(lua, "saved_blocks_start", L -> {
            Wire.Table t = (Wire.Table) Wire.read(L.toBuffer(2));
            int[] xyz = new int[t.array.size()];
            for (int i = 0; i < xyz.length; i++) xyz[i] = (int) Math.floor(((Number) t.array.get(i)).doubleValue());
            @SuppressWarnings("unchecked")
            Object r = io.github.kupfermeister.lullaby.nms.SavedBlocks.start(
                    (net.minecraft.resources.ResourceKey<net.minecraft.world.level.Level>) slots.get(slot(L, 1)), xyz);
            if (r instanceof Integer job) L.push(job);
            else L.push((java.nio.ByteBuffer) r);
            return 1;
        });
        // a job number -> nil while it reads, else the wire bytes
        add(lua, "saved_blocks_poll", L -> {
            java.nio.ByteBuffer r = io.github.kupfermeister.lullaby.nms.SavedBlocks.poll((int) L.toInteger(1));
            if (r == null) return 0;
            L.push(r);
            return 1;
        });
        // config saved_block_cache: chunks kept in memory
        addFree(lua, "saved_blocks_cache", L -> {
            io.github.kupfermeister.lullaby.nms.SavedBlocks.setCacheSize((int) L.toInteger(1));
            return 0;
        });
        // Chunks: a world slot and the chunk's x, z (a chunk object has no slot of its own, like a block).
        add(lua, "chunk_loaded", L -> {
            L.push(Entities.chunkLoaded(slots.get(slot(L, 1)), (int) L.toInteger(2), (int) L.toInteger(3)));
            return 1;
        });
        add(lua, "chunk_entities", L -> {
            List<org.bukkit.entity.Entity> list = Entities.chunkEntities(slots.get(slot(L, 1)), (int) L.toInteger(2),
                    (int) L.toInteger(3));
            return list == null ? 0 : ToLua.entities(L, list, slots::add);
        });
        // The small fields of worlds, chunks, blocks, block states and the server (nms/WorldFields.java owns the lists)
        addFree(lua, "object_fields", L -> {
            L.push(String.join("\n", io.github.kupfermeister.lullaby.nms.WorldFields.worldFields(),
                    io.github.kupfermeister.lullaby.nms.WorldFields.chunkFields(), io.github.kupfermeister.lullaby.nms.WorldFields.blockFields(),
                    io.github.kupfermeister.lullaby.nms.WorldFields.stateFields(), io.github.kupfermeister.lullaby.nms.WorldFields.serverFields()));
            return 1;
        });
        add(lua, "world_get", L -> ToLua.object(L, io.github.kupfermeister.lullaby.nms.WorldFields.world(slots.get(slot(L, 1)),
                (int) L.toInteger(2)), slots::add));
        add(lua, "chunk_get", L -> ToLua.object(L, io.github.kupfermeister.lullaby.nms.WorldFields.chunk(slots.get(slot(L, 1)),
                (int) L.toInteger(2), (int) L.toInteger(3), (int) L.toInteger(4)), slots::add));
        add(lua, "block_get", L -> ToLua.object(L, io.github.kupfermeister.lullaby.nms.WorldFields.block(slots.get(slot(L, 1)),
                (int) L.toInteger(2), (int) L.toInteger(3), (int) L.toInteger(4), (int) L.toInteger(5)), slots::add));
        add(lua, "state_get", L -> ToLua.object(L, io.github.kupfermeister.lullaby.nms.WorldFields.state((int) L.toInteger(1),
                (int) L.toInteger(2)), slots::add));
        add(lua, "server_get", L -> ToLua.object(L, io.github.kupfermeister.lullaby.nms.WorldFields.server((int) L.toInteger(1)), slots::add));
        add(lua, "world_modify", L -> {
            L.push(io.github.kupfermeister.lullaby.nms.WorldFields.modifyWorld(Wire.read(L.toBuffer(1)), slots::get));
            return 1;
        });
        add(lua, "chunk_modify", L -> {
            L.push(io.github.kupfermeister.lullaby.nms.WorldFields.modifyChunk(Wire.read(L.toBuffer(1)), slots::get));
            return 1;
        });
    }
}
