package io.github.kupfermeister.lullaby.lua;

import io.github.kupfermeister.lullaby.Engine;
import io.github.kupfermeister.lullaby.nms.Fields;
import io.github.kupfermeister.lullaby.nms.PlayerGroups;
import io.github.kupfermeister.lullaby.nms.WorldRules;
import io.github.kupfermeister.lullaby.nms.Worlds;
import java.util.UUID;
import net.minecraft.world.item.ItemStack;
import party.iroiro.luajava.Lua;

import static io.github.kupfermeister.lullaby.lua.JavaFunctions.add;
import static io.github.kupfermeister.lullaby.lua.JavaFunctions.slot;
import static io.github.kupfermeister.lullaby.lua.LuaText.push;
import static io.github.kupfermeister.lullaby.lua.LuaText.string;

/**
 * The J functions of inventories.lua: a player's inventory or ender chest, live or one group's saved one
 * (nms/PlayerGroups.java). An inventory crosses as the player's slot, ender (boolean) and the group (nil: live);
 * the slot as a wire table { slot = } so its errors read like any field's; an item as its slot (0: empty).
 */
final class InventoryFunctions {

    private InventoryFunctions() {
    }

    static void fill(Lua lua, Engine engine, Slots slots) {
        WorldRules rules = engine.worldRules();
        // The group of a world (by name or id; it needn't be loaded).
        add(lua, "inventory_group", L -> {
            push(L, rules.group(Worlds.fullId(string(L, 2), "world", string(L, 1))));
            return 1;
        });
        add(lua, "inventory_item", L -> {
            PlayerGroups.Target t = target(L, slots);
            Fields a = new Fields(string(L, 5), Wire.read(L.toBuffer(4)));
            int n = PlayerGroups.slot(a, t);
            a.done();
            ItemStack item = PlayerGroups.get(t, n);
            if (item.isEmpty()) return 0;
            L.push(slots.add(item));
            return 1;
        });
        add(lua, "inventory_set", L -> {
            PlayerGroups.Target t = target(L, slots);
            Fields a = new Fields("modify_inventory_slot{}", Wire.read(L.toBuffer(4)));
            int n = PlayerGroups.slot(a, t);
            a.done();
            int item = slot(L, 5);
            PlayerGroups.set(t, n, item == 0 ? ItemStack.EMPTY : (ItemStack) slots.get(item));
            return 0;
        });
        add(lua, "inventory_size", L -> {
            L.push(target(L, slots).size());
            return 1;
        });
    }

    /** Stack positions 1-3: the player's slot, ender, the group (nil: the live one). */
    private static PlayerGroups.Target target(Lua L, Slots slots) {
        UUID player = (UUID) slots.get(slot(L, 1));
        String group = L.isNil(3) ? null : string(L, 3);
        return new PlayerGroups.Target(player, L.toBoolean(2), group);
    }
}
