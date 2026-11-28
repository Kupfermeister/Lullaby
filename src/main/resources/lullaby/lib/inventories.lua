-- Lullaby library: inventories (Java side: nms/PlayerGroups.java, lua/InventoryFunctions.java).
--
--   player.inventory / player.ender_chest          -> inventory (live: what the player has now)
--   player.inventory{ world = "arena" }            -> inventory of that world's inventory group (register_world{ })
--   player.inventory{ inventory = "arena" }        -> the same, by the group's name
--   inv.item_in_slot{ slot = "hotbar.0" | 4 }      -> item_stack or nil
--   modify_inventory_slot{ inventory, slot, item } puts an item (or nil: nothing) into a slot
-- An inventory is a player, a flag (ender chest or not) and a group (nil: live). Each exists once, so == works.
local J, lib, I = ...

local type, error, setmetatable, tostring = type, error, setmetatable, tostring
local kind_of, slot_of = I.kind_of, I.slot_of
local meta_of = I.debug_getmetatable

local parts = setmetatable({}, { __mode = "k" })  -- inventory -> { player, ender, group (nil: live) }
local by_key = setmetatable({}, { __mode = "v" }) -- "uuid|e|group" -> inventory

local INVENTORY = { __metatable = false }
I.object_meta.inventory = INVENTORY

local function inventory(p, ender, group)
	local key = p.uuid .. (ender and "|e|" or "|i|") .. (group or "")
	local inv = by_key[key]
	if not inv then
		inv = setmetatable({}, INVENTORY)
		parts[inv] = { p, ender, group }
		kind_of[inv] = "inventory"
		by_key[key] = inv
	end
	return inv
end

-- player.inventory and player.ender_chest (entities.lua asks here).
function I.player_inventory(p, ender)
	return inventory(p, ender, nil)
end

-- The Java side's three values of an inventory: the player's slot, ender, the group (nil: live).
local function target(inv)
	local t = parts[inv]
	return slot_of[t[1]], t[2], t[3]
end

local ITEM_TAKES = I.takes(0, "slot")

-- inv.item_in_slot{ slot = } (inv:item_in_slot{ } works too).
local function item_in_slot(inv)
	return function(x, y)
		local a = x
		if x == inv then a = y end
		-- FORMAT: item_in_slot without { }
		if type(a) ~= "table" or meta_of(a) ~= nil then
			error("item_in_slot needs { }: inv.item_in_slot{ slot = \"hotbar.0\" }", 2)
		end
		I.only(a, "item_in_slot{}", ITEM_TAKES, 2)
		local ps, ender, group = target(inv)
		local slot = J.inventory_item(ps, ender, group, I.wire({ slot = a.slot }), "item_in_slot{}")
		return slot and I.new_item(slot) or nil
	end
end

local CALL_TAKES = I.takes(0, "world", "inventory")

INVENTORY.__index = function(inv, key)
	local t = parts[inv]
	if key == "item_in_slot" then return item_in_slot(inv) end
	if key == "player" then return t[1] end
	if key == "ender" then return t[2] end
	if key == "group" then return t[3] end
	if key == "size" then return J.inventory_size(target(inv)) end
	if key == "string" then return INVENTORY.__tostring(inv) end
	I.no_field("inventory", key, "item_in_slot, player, ender, group, size, string", 2)
end

INVENTORY.__newindex = function(_, key)
	-- FORMAT: assigning to an inventory field
	error("inventory fields can't be changed (." .. tostring(key) .. "): use modify_inventory_slot{ }", 2)
end

-- inv{ world = "arena" } / inv{ inventory = "arena" }: the same player's inventory of that group.
INVENTORY.__call = function(inv, a)
	-- FORMAT: calling an inventory without { }
	if type(a) ~= "table" or meta_of(a) ~= nil then
		error("player.inventory{ world = \"arena\" } needs { } with world or inventory", 2)
	end
	I.only(a, "player.inventory{}", CALL_TAKES, 2)
	local t = parts[inv]
	if a.world ~= nil and a.inventory ~= nil then
		-- FORMAT: both world and inventory given
		error("player.inventory{}: give world or inventory, not both", 2)
	end
	if a.world ~= nil then
		local w = a.world
		if kind_of[w] == "world" then w = tostring(w) end
		-- FORMAT: world of the wrong kind
		if type(w) ~= "string" then error("player.inventory{}: world must be a world or its name, got " .. I.type_name(a.world), 2) end
		return inventory(t[1], t[2], J.inventory_group(w, "player.inventory{}"))
	end
	if a.inventory ~= nil then
		-- FORMAT: inventory group name of the wrong kind
		if type(a.inventory) ~= "string" or a.inventory == "" then
			error("player.inventory{}: inventory must be a group name like \"arena\", got " .. I.type_name(a.inventory), 2)
		end
		return inventory(t[1], t[2], a.inventory)
	end
	return inventory(t[1], t[2], nil)
end

-- FORMAT: an inventory's text form
INVENTORY.__tostring = function(inv)
	local t = parts[inv]
	return (t[2] and "ender chest of " or "inventory of ") .. tostring(t[1]) .. (t[3] and " (group " .. t[3] .. ")" or "")
end

--[[doc
id: inventory
name: inventory
kind: type
group: Items
words: items slots hotbar armor offhand ender chest inventory group kit saved
syntax: player.inventory   player.ender_chest   player.inventory{ world = "arena" }   inv.item_in_slot{ slot = "hotbar.0" }
lead: A player's inventory or ender chest. player.inventory is the live one: what the player has now. player.inventory{ world = "arena" } (or { inventory = "arena" }, by the group's name) is that inventory group's saved one, which the player gets when they go into a world of that group (register_world{ }); for the group they are in now it is the live one. Read a slot with inv.item_in_slot{ slot = }, change one with modify_inventory_slot{ }. Works for offline players too: then it reads and changes the player file.
field: item_in_slot | function | inv.item_in_slot{ slot = "hotbar.0" } gives the item_stack in that slot, nil if it is empty. A slot is a number (Paper's: 0–8 hotbar, 9–35 the rest, 36 feet, 37 legs, 38 chest, 39 head, 40 offhand; an ender chest 0–26) or vanilla's name as commands take it ("hotbar.0", "inventory.4", "armor.head", "weapon.offhand", "enderchest.3", "container.5").
field: player | player | Whose it is.
field: ender | boolean | true for an ender chest.
field: group | text · nil | The inventory group it was asked for; nil for the live one.
field: size | number | How many slots: 43 for an inventory (Paper's numbering: 36 items, 4 armor, offhand, then 41 body and 42 saddle, which players leave empty), 27 for an ender chest.
field: string | text | The text form, for messages: "inventory of player Steve (group arena)".
example:
  local sword = player.inventory.item_in_slot{
    slot = "hotbar.0",
  }
  local stored = player.ender_chest{ world = "arena" }.item_in_slot{
    slot = 4,
  }
note: The groups are kept inside the player's own vanilla file, so they are saved together, in the same write as the rest of the player: no item can exist in two groups at once.
expert: Java object | the player's UUID, ender chest or not, and the group; each read goes to the player (online: memory; offline: the player file)
expert: Stays valid | always (an offline player: as long as the player file exists)
expert: Compare | == is the same player, kind and group (each exists once)
expert: Cost | a slot read online 2–10 µs; offline it reads the player file: 0.2–2 ms (guess, not measured)
status: unconfirmed
]]

local MODIFY_TAKES = I.takes(0, "inventory", "slot", "item")
--[[doc
name: modify_inventory_slot{ }
kind: doing
group: Items
words: set give put item slot inventory hotbar armor ender chest clear remove kit
syntax: modify_inventory_slot{ inventory = inventory, slot = number | text, item = item_stack | text | table | nil }
lead: Puts an item into one slot of an inventory, replacing what is there; item = nil (or left out) empties the slot. Works on the live inventory, on a group's saved one and on offline players.
arg: inventory | inventory | Which one: player.inventory, player.ender_chest, player.inventory{ world = "arena" }, ...
arg: slot | number · text | The slot, as item_in_slot takes it ("hotbar.0", "armor.head", 40, ...).
arg: item? | item_stack · text · table · nil | The item: an item_stack, item text like "diamond_sword[damage=5]" or a codec table (as item_stack( ) takes them). A copy goes in. nil: the slot is emptied.
returns: nothing
try: /lullaby run modify_inventory_slot{ inventory = me.inventory, slot = "armor.head", item = "carved_pumpkin" }
example:
  -- an arena kit, put in while the player is still elsewhere
  modify_inventory_slot{
    inventory = player.inventory{ world = "arena" },
    slot = "hotbar.0",
    item = "iron_sword",
  }
  modify_inventory_slot{
    inventory = player.inventory,
    slot = "weapon.offhand",
    item = nil,
  }
expert: Thread | main thread, like every script
expert: Cost | online 2–20 µs; offline it reads and writes the player file: 0.5–5 ms (guess, not measured)
expert: Under the hood | live: vanilla's Inventory or ender chest setItem; a saved group: the group's entry in the player's plugin data (vanilla's own keys and codecs); offline: the player file, written next to it and swapped in as vanilla saves it (.dat_old kept)
expert: Can fail | an unknown field, inventory not an inventory, a slot this inventory doesn't have, an item that isn't one, an offline player who never joined, the player file can't be read or written
expert: Reload | changes stay
expert: Time limit | checked: it calls into the game, so a script over script_time_limit stops here with the normal red error
status: unconfirmed
]]
function lib.modify_inventory_slot(a)
	-- FORMAT: modify_inventory_slot{} without { }
	if type(a) ~= "table" then error("modify_inventory_slot{} needs { }: modify_inventory_slot{ inventory = p.inventory, slot = 0, item = \"stone\" }", 2) end
	I.only(a, "modify_inventory_slot{}", MODIFY_TAKES, 2)
	-- FORMAT: modify_inventory_slot{} inventory of the wrong kind
	if not parts[a.inventory] then
		error("modify_inventory_slot{}: inventory must be an inventory (player.inventory, player.ender_chest, ...), got " .. I.type_name(a.inventory), 2)
	end
	local item = a.item
	if item ~= nil and I.type_name(item) ~= "item_stack" then item = lib.item_stack(item) end
	local ps, ender, group = target(a.inventory)
	local wire = I.wire({ slot = a.slot })
	if item == nil then
		J.inventory_set(ps, ender, group, wire, 0)
		return
	end
	local slot, helper = I.item_java(item)
	local ok, err = pcall(J.inventory_set, ps, ender, group, wire, slot)
	if helper then I.release(helper) end
	if not ok then error(err, 2) end
end
