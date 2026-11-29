package io.github.kupfermeister.lullaby.lua;

import io.github.kupfermeister.lullaby.nms.ClientEntities;
import io.github.kupfermeister.lullaby.nms.Entities;
import io.github.kupfermeister.lullaby.nms.Nms;
import java.util.UUID;
import party.iroiro.luajava.Lua;

import static io.github.kupfermeister.lullaby.lua.JavaFunctions.add;
import static io.github.kupfermeister.lullaby.lua.JavaFunctions.addFree;
import static io.github.kupfermeister.lullaby.lua.JavaFunctions.pushOrNil;
import static io.github.kupfermeister.lullaby.lua.JavaFunctions.slot;
import static io.github.kupfermeister.lullaby.lua.LuaText.push;
import static io.github.kupfermeister.lullaby.lua.LuaText.string;

/**
 * The J functions of entities.lua: players and entities (nms/Entities.java). An entity's slot holds an Entities.Ref,
 * a player's its UUID; fields go by number.
 */
final class EntityFunctions {

    private EntityFunctions() {
    }

    static void fill(Lua lua, io.github.kupfermeister.lullaby.Engine engine, Slots slots) {
        addFree(lua, "entity_fields", L -> {
            push(L, Entities.fieldList());
            return 1;
        });
        add(lua, "entity_get", L -> ToLua.object(L, Entities.read(slots.get(slot(L, 1)), (int) L.toInteger(2)), slots::add));
        add(lua, "entity_find", L -> ToLua.object(L, Entities.find(string(L, 1)), slots::add));
        add(lua, "effect_add", L -> {
            L.push(io.github.kupfermeister.lullaby.nms.EntityActions.addEffect(Wire.read(L.toBuffer(1)), slots::get));
            return 1;
        });
        add(lua, "effect_clear", L -> {
            L.push(io.github.kupfermeister.lullaby.nms.EntityActions.clearEffect(Wire.read(L.toBuffer(1)), slots::get));
            return 1;
        });
        // The texture type (nms/Textures.java): texture(skin, cape) and texture{ table } give base64 text; a texture's
        // table form; its warnings (the ones known now, returned as lines; a texture that doesn't exist is reported
        // later at the script line that made it).
        add(lua, "texture_make", L -> {
            push(L, io.github.kupfermeister.lullaby.nms.Textures.make(L.isNil(1) ? null : string(L, 1), L.isNil(2) ? null : string(L, 2)));
            return 1;
        });
        add(lua, "texture_from_table", L -> {
            push(L, io.github.kupfermeister.lullaby.nms.Textures.fromTable(io.github.kupfermeister.lullaby.nms.Codecs.plainTree(Wire.read(L.toBuffer(1)), slots::get)));
            return 1;
        });
        add(lua, "texture_table", L -> ToLua.object(L, new Wire.Tree(io.github.kupfermeister.lullaby.nms.Textures.toTable(string(L, 1))), slots::add));
        add(lua, "texture_check", L -> {
            String file = string(L, 2), via = string(L, 4);
            int line = (int) L.toInteger(3);
            var reporter = engine.errors();
            push(L, String.join("\n", io.github.kupfermeister.lullaby.nms.Textures.check(string(L, 1),
                    message -> reporter.report("warning", file, line, via, message))));
            return 1;
        });
        add(lua, "client_modify", L -> {
            L.push(io.github.kupfermeister.lullaby.nms.EntityActions.clientsideModify(Wire.read(L.toBuffer(1)), slots::get));
            return 1;
        });
        add(lua, "entity_modify", L -> {
            L.push(Entities.modify(Wire.read(L.toBuffer(1)), slots::get));
            return 1;
        });
        add(lua, "entity_teleport", L -> {
            L.push(Entities.teleport(Wire.read(L.toBuffer(1)), slots::get));
            return 1;
        });
        // register_entity{ } (nms/EntityKinds.java): a load begins, one kind (the whole { } as a wire table; errors at
        // the script's line), the load ended (the kinds take effect).
        addFree(lua, "entities_begin", L -> {
            io.github.kupfermeister.lullaby.nms.EntityKinds.begin();
            return 0;
        });
        add(lua, "entity_register", L -> {
            io.github.kupfermeister.lullaby.nms.EntityKinds.register(Wire.read(L.toBuffer(1)));
            return 0;
        });
        addFree(lua, "entities_declare", L -> {
            io.github.kupfermeister.lullaby.nms.EntityKinds.declared();
            return 0;
        });
        addFree(lua, "blueprint_fields", L -> {
            push(L, Entities.blueprintFields());
            return 1;
        });
        add(lua, "blueprint_check", L -> {
            push(L, Entities.blueprintCheck(Wire.read(L.toBuffer(1)), slots::get));
            return 1;
        });
        add(lua, "entity_summon", L -> ToLua.object(L, Entities.summon(Wire.read(L.toBuffer(1)), slots::get), slots::add));
        add(lua, "entity_remove", L -> {
            L.push(Entities.remove(Wire.read(L.toBuffer(1)), slots::get));
            return 1;
        });
        // Arguments: wire bytes, the config's clientside_entity_limit (-1: none). Results: uuid text, new slot.
        add(lua, "client_summon", L -> {
            ClientEntities.Fake f = ClientEntities.summon(Wire.read(L.toBuffer(1)), slots::get, (int) L.toInteger(2));
            push(L, Entities.read(f, 0).toString()); // field 0 is uuid
            L.push(slots.add(f));
            return 2;
        });
        add(lua, "client_viewers", L -> {
            push(L, ClientEntities.viewerList(slots.get(slot(L, 1))));
            return 1;
        });
        add(lua, "player_slot", L -> {
            L.push(slots.add(UUID.fromString(string(L, 1))));
            return 1;
        });
        add(lua, "player_name", L -> pushOrNil(L, Nms.playerName(slots.get(slot(L, 1)))));
        add(lua, "player_online", L -> {
            L.push(Nms.isOnline(slots.get(slot(L, 1))));
            return 1;
        });
        add(lua, "player_find", L -> {
            UUID uuid = Nms.findPlayer(string(L, 1));
            return pushOrNil(L, uuid == null ? null : uuid.toString());
        });
    }
}
