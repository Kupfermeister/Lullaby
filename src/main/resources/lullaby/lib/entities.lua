-- Lullaby library: players and entities, and what only they have (damage, profile, effect). Also the base every
-- object kind shares (I.object_meta, I.object_kind) and I.from_java, the one place Java values become Lua values.
--
-- Objects (player, entity, world, block, chunk) are hand-made: each one exists once (cached), so == works and they
-- can be table keys. Their identity (a UUID, an id, a position) is kept in private tables, never on the object, and
-- every field is read from Java when asked. Reading a name an object doesn't have is an error (I.no_field), never
-- nil. Fields and methods are added only with Kupfermeister's yes. Worlds, blocks, chunks: blocks.lua.
--   player("Notch") / player(uuid text)  -> player or nil (online, or has played here)     p.name  p.uuid  p.online,
--                                           and every entity field (a player is an entity; offline they read nil)
--   entity(uuid text)                    -> entity (or player) or nil if none is loaded    e.uuid e.type e.pos ... (the
--                                           field list is Java's: nms/Entities.java)
--   modify_entity{ entity = e, fire_time = , ai = , food = , display_data = , ... }   changes an entity -> true, false
--                                        if it is gone; fields the entity doesn't have are ignored
--   teleport{ entity = e, location = }   as /tp
--   remove_entity{ entity = e }          removes it (no drops, no death)
--   blueprint{ type = , ...fields }      a value: an entity to make, the same fields as modify_entity; e.blueprint copies
--   summon{ blueprint = b | type = , location = , ...fields }   a real entity
--   clientside_summon{ blueprint = b | type = , location = , player = | players = , persist = , lifetime = , ... }
--                                        a client_entity: only in its viewers' games (nms/ClientEntities.java)
--   damage (from events: e.damage_source)  d.type  d.direct  d.causing  d.pos
local J, lib, I = ...

local type, error, setmetatable, tostring, tonumber, raw_next = type, error, setmetatable, tostring, tonumber, next
local rawget = rawget
local gmatch, concat = string.gmatch, table.concat
local meta_of = I.debug_getmetatable

local WEAK_KEYS = { __mode = "k" }
local WEAK_VALUES = { __mode = "v" }
local kind_of = I.kind_of
I.object_meta = {} -- kind -> metatable of each object kind (the wire tags them, see lazy.lua)
local slot_of = I.slot_of -- object -> its number in Java (Slots.java)

-- "player", "entity", "world", "block", "chunk" for Lullaby objects, nil for anything else.
function I.object_kind(value)
	return kind_of[value]
end

-- ---------------------------------------------------------------------------------------------------------------
-- Players
-- ---------------------------------------------------------------------------------------------------------------

-- Entity fields: Java owns the list (Entities.java); names cross once, here, and every read sends only a number.
-- uuid is answered in Lua (it is the object's identity).
local ENTITY_FIELDS, entity_names = {}, {}
for name, number in gmatch(J.entity_fields(), "([%w_]+)=(%d+)") do
	ENTITY_FIELDS[name] = tonumber(number)
	entity_names[#entity_names + 1] = name
end
local ENTITY_HAS = concat(entity_names, ", ")
local PLAYER_HAS = "name, online, inventory, ender_chest, " .. ENTITY_HAS
local CLIENT_HAS = "viewers, " .. ENTITY_HAS

-- What a blueprint holds besides type: modify_entity's fields (Java's list, Entities.java Change), names only.
local BLUEPRINT_FIELDS = {}
for name in gmatch(J.blueprint_fields(), "[%w_]+") do BLUEPRINT_FIELDS[#BLUEPRINT_FIELDS + 1] = name end
local blueprint_of -- (entity) -> blueprint or nil; below

-- level 3: the script line that read the field (entity_field <- __index <- script)
local function entity_field(o, key, kind, has)
	local number = ENTITY_FIELDS[key]
	if not number then I.no_field(kind, key, has, 3) end
	return I.from_java(J.entity_get(slot_of[o], number))
end

-- Entities and players change only through actions (they use the field names): e.velocity = v is an error. Only
-- e.data = { } works (saved data, data.lua).
local function no_assign(letter, is_player)
	return function(o, key, value)
		if key == "data" then return I.set_entity_data(o, is_player, value, 2) end
		-- FORMAT: an entity or player field assigned with = instead of an action
		error("entity fields can't be changed with = (." .. tostring(key) .. "): use an action: modify_entity{ entity = "
			.. letter .. ", ... }, or teleport{ entity = " .. letter .. ", location = ... }", 2)
	end
end

local player_uuid = setmetatable({}, WEAK_KEYS) -- player -> uuid text
local players = setmetatable({}, WEAK_VALUES)   -- uuid text -> player

local PLAYER_META = {
	__index = function(p, key)
		if key == "uuid" then return player_uuid[p] end
		if key == "name" then return J.player_name(slot_of[p]) end
		if key == "online" then return J.player_online(slot_of[p]) end
		if key == "data" then return I.entity_data(p, true, 2) end
		if key == "inventory" then return I.player_inventory(p, false) end -- inventories.lua
		if key == "ender_chest" then return I.player_inventory(p, true) end
		if key == "blueprint" then return nil end -- players can't be made from a blueprint
		return entity_field(p, key, "player", PLAYER_HAS) -- a player is an entity too (nil while offline)
	end,
	__newindex = no_assign("p", true),
	__tostring = function(p) return "player " .. (J.player_name(slot_of[p]) or player_uuid[p]) end, -- FORMAT
	__metatable = false,
}
I.object_meta.player = PLAYER_META
I.text_forms[PLAYER_META] = function(p) return player_uuid[p] end -- tostring(p): the UUID, player( ) reads it back

function I.player_by_uuid(uuid)
	local p = players[uuid]
	if not p then
		p = setmetatable({}, PLAYER_META)
		player_uuid[p] = uuid
		kind_of[p] = "player"
		I.give_slot(p, J.player_slot(uuid))
		players[uuid] = p
	end
	return p
end

--[[doc
name: player( )
kind: reading
group: Players
words: get find user name uuid
syntax: player( text ) → player | nil
lead: A player by name or UUID: online, or one who has played on this server before. nil if none. Each player exists once, so == works, online and offline. A player is an entity too: every field of entity( ) works on player (player.pos, player.health, ...) and reads nil while the player is offline; modify_entity{ entity = player, ... } changes an online player.
arg: name | text · player | Name or UUID (a player is returned as is).
returns: player · nil
is: entity
field: uuid | text | The UUID, lowercase with dashes. Also while offline.
field: name | text · nil | The name; for an offline player the one the server last saw (nil if it never saw one).
field: online | boolean | Whether the player is online now.
field: inventory | inventory | The player's inventory as it is now (live), also offline (then it reads and changes the player file). player.inventory{ world = "arena" } gives the saved inventory of that world's inventory group (see register_world{ }); for the group the player is in now that is the live one.
field: ender_chest | inventory | The player's ender chest, live; player.ender_chest{ world = "arena" } that group's, as for inventory.
field: data | table | Saved data of this player, a table that stays like server.data (it takes the same values, see server). It is entity.data, the same field, kept in the player's own file (playerdata/<uuid>.dat in the main world's folder), so it travels with that file. Works online and offline: an offline player's data is read from the file, and a change is written into the file at the next save. A player who never joined has no file yet: then player.data is an error. player.data = { } starts over.
set: data | player.data = { } (a new table)
note: player.data reaches the player file when Paper saves the player: at quit, on Paper's timer for each online player (player-auto-save in paper-global.yml), at reload and stop. If something else changes an offline player's file (a tool), the file wins when they join.
example:
  on{ "PlayerJoinEvent", function(event)
    local data = event.player.data
    data.joins = (data.joins or 0) + 1
  end }
  -- also while offline
  local notch = player("Notch")
  if notch then notch.data.coins = (notch.data.coins or 0) + 10 end
expert: Thread | main thread, like every script
expert: Cost | online: 1–5 µs; an offline name may read the server's player cache: 5 µs–5 ms (guess, not measured)
expert: Under the hood | Nms.findPlayer: online players first, then players who played here before
expert: Can fail | x not text or a player; an unknown name gives nil, no error
expert: Reload | player objects are made new after reload
expert: Time limit | checked: it calls into the game, so a script over script_time_limit stops here with the normal red error
status: unconfirmed
]]
function lib.player(x)
	if player_uuid[x] then return x end
	if type(x) ~= "string" then error("player: needs a name or UUID text, got " .. I.type_name(x), 2) end
	local uuid = J.player_find(x)
	return uuid and I.player_by_uuid(uuid) or nil
end

-- ---------------------------------------------------------------------------------------------------------------
-- Entities (every entity that is not a player; players above are entities too)
-- ---------------------------------------------------------------------------------------------------------------

local entity_uuid = setmetatable({}, WEAK_KEYS) -- entity -> uuid text
local entities = setmetatable({}, WEAK_VALUES)  -- uuid text -> entity

local ENTITY_META = {
	__index = function(e, key)
		if key == "uuid" then return entity_uuid[e] end
		if key == "data" then return I.entity_data(e, false, 2) end
		if key == "blueprint" then return blueprint_of(e) end
		return entity_field(e, key, "entity", ENTITY_HAS)
	end,
	__newindex = no_assign("e", false),
	-- FORMAT: an entity as text: "entity zombie <uuid>", "(gone)" when it is not in the world
	__tostring = function(e)
		local t = e.type
		return "entity " .. (t and (t:gsub("^minecraft:", "")) or "(gone)") .. " " .. entity_uuid[e]
	end,
	__metatable = false,
}
I.object_meta.entity = ENTITY_META
I.text_forms[ENTITY_META] = function(e) return entity_uuid[e] end -- tostring(e): the UUID, entity( ) reads it back

-- Java hands an entity over as its UUID text plus a NEW slot holding it (ToLua.java): the slot keeps the very Java
-- entity even while a spawn event runs, before vanilla can find it by UUID. An entity Lua already has keeps its own
-- slot, and the new one is handed back at once.
function I.entity_from_java(uuid, slot)
	local e = entities[uuid]
	if e then
		I.free_slot(slot)
		return e
	end
	e = setmetatable({}, ENTITY_META)
	entity_uuid[e] = uuid
	kind_of[e] = "entity"
	I.give_slot(e, slot)
	entities[uuid] = e
	return e
end

-- An entity inside another value (a damage's direct and causing): uuid and slot, slot 0 for a player, nil for none.
local function nested_entity(uuid, slot)
	if uuid == nil then return nil end
	if slot == 0 then return I.player_by_uuid(uuid) end
	return I.entity_from_java(uuid, slot)
end

--[[doc
name: entity( )
kind: reading
group: Entities
words: mob creature animal item uuid find living
fields-from: src/main/java/io/github/kupfermeister/lullaby/nms/Entities.java Field
syntax: entity( uuid ) → entity | player | nil
lead: An entity by its UUID, if it is in a loaded chunk right now: a mob, an item on the ground, an arrow, a minecart, ... (an online player gives the player). nil if there is none. Every sort of entity is one entity: a field a sort doesn't have reads nil (an item has no health). Each entity exists once, so == works, and it stays the same object when its chunk unloads and loads again or it changes world. Entities also come from events (entity.entity, entity.damager, ...), from chunks (context.entities) and from summon{ }. Change one with modify_entity{ } and teleport{ }, remove it with remove_entity{ }.
arg: uuid | text · entity | A UUID like "069a79f4-44e9-4726-a5be-fca90e38aaf5" (an entity or player is returned as is).
returns: entity · player · nil
field: uuid | text | The UUID, lowercase with dashes. Also when the entity is gone.
field: data | table | Saved data of this entity, a table that stays like server.data (it takes the same values, see server). It is kept inside the entity, so it goes where the entity goes (into other worlds too) and is gone with it when it dies or is removed. Only while the entity is loaded: when its chunk unloads, the table is saved into it and locked (any use is a red error that says why); read entity.data again when the entity is back. entity.data = { } starts over. A player's is kept in the player file, offline too: see player( ).
set: data | entity.data = { } (a new table; only while loaded); modify_entity{ entity = e, data = { key = value } } changes only the keys given; blueprint{ data = } and summon{ data = } start an entity with data
field: blueprint | blueprint · nil | A copy of this entity as a blueprint: its type and every field modify_entity{ } changes (health, custom_name, display_data, ...) and its saved data, to make more like it with summon{ } or clientside_summon{ }. Fields a blueprint doesn't hold (effects, the player-only ones, other NBT) aren't in it. nil for players and gone entities.
field: type | text | The sort, as vanilla's id: "minecraft:zombie", "minecraft:item". An entity of a new register_entity{ } kind gives the kind's id ("lullaby:wanderer").
field: alive | boolean | false once it is dead or gone (removed, in an unloaded chunk, offline).
field: world | world | The world it is in.
field: pos | vec3 | Where its feet are.
field: location | location | World, position and direction (yaw, pitch) at once.
field: velocity | vec3 | Its motion in blocks per tick (vanilla's delta movement). modify_entity{ } changes it.
field: on_ground | boolean | Whether it stands on something.
field: health | number · nil | Health points (2 per heart); nil for entities without health (items, arrows, minecarts, ...). modify_entity{ } changes it.
field: max_health | number · nil | Its highest health; nil for entities without health. modify_entity{ } changes it.
field: absorption | number · nil | Yellow extra hearts, in health points; nil for entities without health. modify_entity{ } changes it.
field: custom_name | text_component · nil | The name given with a name tag or a command; nil if it has none. modify_entity{ } changes it.
field: custom_name_visible | boolean | Whether the name shows always, not only when someone looks at it up close. modify_entity{ } changes it.
field: vehicle | entity · player · nil | What it rides (a boat, a horse, ...); nil if nothing.
field: glowing | boolean | Whether it has the white outline seen through walls (vanilla's Glowing tag; the glowing effect is apart). modify_entity{ } changes it, and so do all the fields below.
field: silent | boolean | Whether it makes no sounds.
field: gravity | boolean | false: it doesn't fall (vanilla's NoGravity tag).
field: invulnerable | boolean | Whether nothing hurts it except /kill, the void and creative players (vanilla's Invulnerable tag).
field: persistent | boolean · nil | Whether the mob never despawns (vanilla's PersistenceRequired; a name tag sets it too). nil for entities that aren't mobs.
field: visible | boolean | false: invisible, like the potion but without particles; armor and held items still show.
field: collidable | boolean · nil | false: other entities don't push it and it doesn't push them. nil for entities without health.
field: fire_time | number | Ticks it keeps burning; 0 or less: not burning (vanilla counts below 0 after a fire).
field: freeze_time | number | Ticks it has been freezing in powder snow (140 and more: frozen, it takes damage).
field: fall_distance | number | Blocks fallen since it last stood on something; landing hurts from about 3.
field: no_damage_time | number | Ticks it can't be hurt again after a hit (vanilla sets 20 on a hit; above 10 only a harder hit counts).
field: air | number | Air left in ticks (300 is a full bar for most); below 0 it drowns.
field: ai | boolean · nil | false: the mob does nothing at all, not even fall or turn its head. nil for entities that aren't mobs (players, items, ...).
field: aware | boolean · nil | false: the mob makes no own choices (no walking, no attacking) but still falls and gets pushed. nil if no mob.
field: target | entity · player · nil | Who the mob is after; nil if nobody or no mob. Mobs with a brain (villagers, piglins, wardens, ...) may pick their own again.
field: can_pickup_items | boolean · nil | Whether the mob picks up items and armor from the ground. nil if no mob.
field: angry | boolean · nil | Whether a mob that can turn angry is angry right now (wolves, bees, endermen, zombified piglins, iron golems, polar bears, ...); nil for other entities.
field: left_handed | boolean · nil | Whether the mob holds and swings with its left hand. nil if no mob.
field: food | number · nil | Player's food bar, 0 to 20 (each drumstick is 2). nil for other entities.
field: saturation | number · nil | Player's hidden food buffer, used up before the food bar. nil if no player.
field: exhaustion | number · nil | Player's hidden hunger counter: at 4 it takes one saturation or food point and starts over. nil if no player.
field: xp | number · nil | Player's XP points inside the current level (the green bar). nil if no player.
field: xp_level | number · nil | Player's XP level (the green number). nil if no player.
field: display_data | table · nil | Everything a display entity (text_display, item_display, block_display) shows, as one table: see display_data. Your own copy; nil for entities that are no display. modify_entity{ } changes it.
field: eye_pos | vec3 | Where its eyes are (pos plus eye_height): where it looks from.
field: eye_height | number | How high its eyes are above its feet, in blocks (changes when it sneaks, swims or sleeps).
field: height | number | Its hitbox's height in blocks.
field: width | number | Its hitbox's width in blocks.
field: body_rotation | number · nil | Which way its body faces, in degrees like a yaw (vanilla's body rotation; the head and location.rot.yaw can point elsewhere). Players' games turn the body by themselves (vanilla sends no body rotation), so this is the server's value, which they follow closely. Read only: a body follows the facing (location.rot.yaw, which teleport{ } and /rotate change) and the walking direction by itself. nil for entities without health.
field: age | number | Ticks it has existed (vanilla's tickCount; starts at 0 again when its chunk loads).
field: chunk | chunk | The chunk it is in.
field: passengers | list of entity | What rides it, in order (the first steers); an empty list if nothing.
field: scoreboard_tags | list of text | Its scoreboard tags (/tag), sorted. modify_entity{ } replaces them all.
field: team | text · nil | The name of its scoreboard team (/team); nil if none.
field: baby | boolean · nil | Whether it is a baby; nil for entities without health. modify_entity{ } changes it (mobs that have babies).
field: sneaking | boolean | Whether it sneaks (for a player: holds shift).
field: sprinting | boolean | Whether it sprints.
field: swimming | boolean | Whether it swims (the lying swim pose under water).
field: gliding | boolean · nil | Whether it flies with an elytra. nil for entities without health.
field: sleeping | boolean · nil | Whether it lies in a bed. nil for entities without health.
field: blocking | boolean · nil | Whether it holds up a shield that blocks right now. nil for entities without health.
field: in_water | boolean | Whether it touches water.
field: in_lava | boolean | Whether it touches lava.
field: in_rain | boolean | Whether rain falls on it.
field: equipment | table · nil | What it wears and holds, by vanilla's slot names: { mainhand = item_stack, offhand = , head = , chest = , legs = , feet = , body = (horse armor, wolf armor, ...), saddle = }; empty slots are left out. Your own copies. nil for entities without health. modify_entity{ } changes the slots given.
field: effects | list of effect | Its potion effects; an empty list if none (also for entities without health). add_effect{ } and clear_effect{ } change them.
field: attributes | table · nil | Every attribute it has, by id (movement_speed, max_health, ...; vanilla's own without minecraft:): { base = number, value = number after modifiers, default = the attribute's default, modifiers = { { id = text, amount = number, operation = "add_value" | "add_multiplied_base" | "add_multiplied_total", saved = boolean }, ... } }; saved is false for modifiers that come and go by themselves (equipment, effects, sprinting): vanilla saves only the others. A copy. modify_entity{ } changes them. nil for entities without health.
field: components | table | Vanilla's entity components it takes (what a spawn egg can give it), by full id, in vanilla's own shape: { ["minecraft:wolf/variant"] = "minecraft:pale", ["minecraft:wolf/collar"] = "red", ... } (short keys work when changing). Each is also its own field, named after the part behind the last "/" (variant, collar, sound_variant, color, profile, ...: see the component fields below). Which entity takes which is read from the game itself. A copy. modify_entity{ } changes them.
field: memories | table · nil | The brain memories vanilla saves with it (home, job_site, meeting_point, angry_at, universal_anger, liked_player, play_dead_ticks, admiring_disabled, the cooldowns, ...: the rule is vanilla's own, so it is every memory vanilla writes into the entity's save): { home = global_pos, angry_at = entity or UUID text, is_panicking = true, ... }; a memory that runs out is { value = , ticks_left = number }. Only the memories it has a value in. The other memories (what it sees, where it walks) are worked out by its brain every few ticks and aren't here. A copy. modify_entity{ } changes them. nil for entities without health.
field: killer | entity · player · nil | Who gets the kill if it dies now (vanilla's kill credit: who hurt it last, for a while); nil if no one.
field: last_damage | damage · nil | What hurt it last (for a while after the hit); nil if nothing.
field: leash_holder | entity · player · nil | What holds its lead; nil if none.
field: gamemode | text · nil | Player's game mode: "survival", "creative", "adventure" or "spectator". nil if no player. modify_entity{ } changes it (as /gamemode); clientside_modify_entity{ } shows another one to some players.
field: flying | boolean · nil | Whether the player flies right now. nil if no player. modify_entity{ } changes it (only while can_fly).
field: can_fly | boolean · nil | Whether the player may fly (double jump to start). nil if no player. modify_entity{ } changes it.
field: fly_speed | number · nil | How fast the player flies (vanilla's default 0.05). nil if no player. modify_entity{ } changes it.
field: op | boolean · nil | Whether the player is an operator. nil if no player.
field: ping | number · nil | The player's ping in milliseconds, as the tab list shows it. nil if no player.
field: locale | text · nil | The player's game language, like "en_us" or "de_de". nil if no player.
field: client_brand | text · nil | What game the player uses, as it says itself: "vanilla", "fabric", ...; nil until it said so, or if no player.
field: view_distance | number · nil | The render distance set in the player's game, in chunks (the server may send fewer). nil if no player.
field: cursor_item | item_stack · nil | The item the player holds on the mouse in an open inventory; nil if none. modify_entity{ } changes it.
field: held_slot | number · nil | The hotbar slot the player holds, 0 to 8. nil if no player. modify_entity{ } changes it.
field: tab_name | text_component · nil | The player's name in the tab list; nil while it is the normal name. modify_entity{ } changes it.
field: key_pressed | table · nil | The movement keys the player holds now, as their game last said: { forward, backward, left, right, jump, shift, sprint } each true or false (the same seven as the input event's player_input). nil if no player.
field: shown_commands | list of text · nil | The commands the player's game is told about (chat suggestions and tab completion), by their first word; nil: all (default). modify_entity{ } changes it.
field: allowed_commands | list of text · nil | The commands the player may run, by their first word; nil: all (default). Any other gets vanilla's own "Unknown or incomplete command" reply. modify_entity{ } changes it.
note: A gone entity (dead, removed, in an unloaded chunk) reads nil everywhere except uuid and alive (false); it comes back by itself when its chunk loads again. Fields are read from the game each time: keep the value (local pos = entity.pos) when you need it twice. A name an entity doesn't have at all (entity.helth) is an error that lists the fields.
example:
  local target = entity("069a79f4-44e9-4726-a5be-fca90e38aaf5")
  if target and target.alive then print(target.type, target.pos, target.health) end
expert: Thread | main thread, like every script
expert: Cost | entity( ): 1–10 µs; a field: 1–5 µs, a Java call each read (guess, not measured)
expert: Under the hood | nms/Entities.java: the slot keeps the vanilla entity and its UUID; once that entity is removed (unloaded, changed world) the UUID is looked up again in every world (vanilla's LevelEntityGetter), never loading a chunk
expert: Can fail | x not text or an entity; a field it doesn't have (the error lists them); an unknown UUID gives nil
expert: Reload | entity objects are made new after reload
expert: Time limit | checked: it calls into the game, so a script over script_time_limit stops here with the normal red error
status: unconfirmed
]]
function lib.entity(x)
	local kind = kind_of[x]
	if kind == "entity" or kind == "player" then return x end
	-- FORMAT: entity( ) of something that isn't text
	if type(x) ~= "string" then error("entity: needs a UUID text, got " .. I.type_name(x), 2) end
	return I.from_java(J.entity_find(x))
end

-- The entity actions below: Java checks the names and values (Entities.java owns what each takes). Lua checks only what
-- Java can't see: the entity object (sent as its slot number), and objects inside the values (a location's world, a
-- target), since an object's identity doesn't cross the wire.
-- level 3: the script line (entity_action <- the action <- script)
-- What only Lua can see in entity fields, made ready for Java (Textures.java, Memories.java): profile = player goes
-- as the player's number (Java takes the online player's whole profile); in memories an entity or player goes as its
-- UUID text, a location or block as a global_pos. Returns a copy when it changes anything (the script's tables stay).
local function memory_value(v)
	local kind = kind_of[v]
	if kind == "entity" or kind == "player" then return v.uuid end
	if kind == "block" then return lib.global_pos(v.world.id, v.pos) end
	if I.type_name(v) == "location" then
		local pos = v[2]
		return lib.global_pos(v[1].id, I.new_block_pos(math.floor(pos[1]), math.floor(pos[2]), math.floor(pos[3])))
	end
	if type(v) == "table" and meta_of(v) == nil then
		local out = {}
		for key, value in raw_next, v do out[key] = memory_value(value) end
		return out
	end
	return v
end

-- data (saved data) is Lua's own (data.lua): it never goes to Java, the actions put it into entity.data themselves.
function I.entity_values(t)
	local memories, profile = t.memories, t.profile
	local fix_memories = type(memories) == "table" and meta_of(memories) == nil
	local fix_profile = kind_of[profile] == "player"
	if not fix_memories and not fix_profile and t.data == nil then return t end
	local w = {}
	for key, value in raw_next, t do if key ~= "data" then w[key] = value end end
	if fix_memories then w.memories = memory_value(memories) end
	if fix_profile then w.profile = slot_of[profile] end
	return w
end

-- data = { } of modify_entity{ }, blueprint{ } and summon{ }: Lua checks only that it is a plain table (data.lua
-- checks the values when it saves, as for entity.data). level: where the error points (1 = the caller).
local function check_data(name, value, level)
	-- FORMAT: data that isn't a plain table
	if type(value) ~= "table" or meta_of(value) ~= nil then
		error(name .. ": data must be a table { }, got " .. I.type_name(value), level + 1)
	end
end

-- Puts data's keys into the entity's saved data (other keys stay). copies: deep copies, so a blueprint's table is
-- never shared by the entities made from it.
-- copy( ) of the blueprints below (declared here so modify_entity{ entities = } can give each entity its own data)
local copy

local function merge_data(e, is_player, values, copies, level)
	local d = I.entity_data(e, is_player, level + 1)
	for key, value in raw_next, values do d[key] = copies and copies(value) or value end
end

local function entity_action(name, a, example)
	-- FORMAT: an entity action called without { }
	if type(a) ~= "table" then error(name .. " needs { }: " .. example, 3) end
	local e = a.entity
	local kind = kind_of[e]
	-- FORMAT: an entity action without an entity, player or client_entity
	if kind ~= "entity" and kind ~= "player" and kind ~= "client_entity" then
		error(name .. "{}: entity must be an entity, a player or a client_entity, got " .. I.type_name(e), 3)
	end
	local t = {}
	for key, value in raw_next, a do t[key] = value end
	t.entity = slot_of[e]
	return t
end

local modify_one -- the one-target action, below lib.modify_entity (the doc block must sit right above lib.modify_entity)
local MODIFY_KINDS = { entity = true, player = true, client_entity = true, block_part = true }
--[[doc
name: modify_entity{ }
kind: doing
group: Entities
words: set change modify adjust health heal hearts kill max absorption yellow golden velocity motion push launch throw knockback name nametag glow outline silent sound gravity float invulnerable god despawn persistent invisible hidden collide push fire burn freeze fall air drown ai brain aware target attack pickup angry left hand food hunger saturation exhaustion xp experience level display text hologram interpolate scale rotate
sets: entity
syntax: modify_entity{ entity = entity | player | client_entity | block_part | entities = { ... }, health = number, velocity = vec3, glowing = boolean, ai = boolean, food = number, display_data = table, ... }
lead: Changes an entity, an online player or a client_entity. Give the entity and one or more of the fields below: the same names as the fields you read (entity.health, entity.velocity, entity.ai). Every value is checked before anything changes. A field this entity doesn't have (food on a zombie, ai on an item, display_data on a pig) is ignored, so one call can go to entities of every sort; a name no entity has (helth) is an error. Teleporting has its own action: teleport{ }. The same fields go into blueprint{ }, summon{ } and clientside_summon{ }.
arg: entity / entities | entity · player · client_entity · block_part · list of those | What to change: one, or a list (exactly one of the two; each gets its own copy of data). On a client_entity or a block_part (block.parts.pen: an entity register_block{ } shows at a block) only what players see changes anything (ai, target and the like do nothing there; target is ignored). A block_part also takes reset = true: back to how register_block{ } shows it.
arg: max_health? | number | Entities with health only. Its highest health (the max_health attribute; vanilla allows 1 to 1024). Health above it drops to it. Changes before health, so both can be given at once.
arg: health? | number | Entities with health only. Its health, kept between 0 and max_health as vanilla does; 0 kills it. It is no hit: no armor, no knockback, no red flash (hurt{ } will do that). To add some: health = entity.health + 4.
arg: absorption? | number | Entities with health only. Yellow extra hearts in health points (4 is two hearts), 0 or more; 0 removes them. They stay until hits use them up, as with a golden apple.
arg: velocity? | vec3 | Its motion in blocks per tick (1 block per tick is 20 blocks per second); it replaces the motion it had, then air and gravity slow it as usual.
arg: custom_name? | text · text_component · false | The name above it: text is shown exactly as written, a text_component ({ text = "Boss", color = "red" }) can have colors; false removes it. A player's own name doesn't change (only what some plugins show).
arg: custom_name_visible? | boolean | true: the name shows always, not only up close.
arg: glowing? | boolean | The white outline seen through walls (its color follows the scoreboard team).
arg: silent? | boolean | true: it makes no sounds.
arg: gravity? | boolean | false: it doesn't fall and stays in the air.
arg: invulnerable? | boolean | true: nothing hurts it except /kill, the void and creative players.
arg: persistent? | boolean | Mobs only. true: never despawns.
arg: visible? | boolean | false: invisible, like the potion but without particles.
arg: collidable? | boolean | Entities with health only. false: no pushing between it and other entities (a player's own game may still push it a little).
arg: fire_time? | number | Ticks it keeps burning (20 is one second); 0 puts it out.
arg: freeze_time? | number | Ticks of powder-snow freezing; 140 and more freezes it (blue hearts, damage). It thaws by itself out of powder snow.
arg: fall_distance? | number | Blocks it has fallen so far: 0 saves it from fall damage, 20 makes the next landing hurt as from 20 blocks.
arg: no_damage_time? | number | Ticks it can't be hurt again; 0 lets the next hit through at once (fast hits, no cooldown).
arg: air? | number | Air left in ticks; 300 is a full bar for most, below 0 it drowns.
arg: ai? | boolean | Mobs only. false: it does nothing at all (no moving, falling or turning), like vanilla's NoAI tag.
arg: aware? | boolean | Mobs only. false: no own choices (walking, attacking), but it still falls and can be pushed.
arg: target? | entity · player · false | Mobs only. Who it goes after; false: nobody. Must be a living entity. Mobs with a brain (villagers, piglins, wardens, ...) may pick their own again.
arg: can_pickup_items? | boolean | Mobs only. Whether it picks up items and armor from the ground.
arg: angry? | boolean | Mobs that can turn angry only (wolves, bees, endermen, zombified piglins, iron golems, polar bears, ...). true: angry for vanilla's usual time; false: calm at once.
arg: left_handed? | boolean | Mobs only. Holds and swings with the left hand.
arg: food? | number | Players only. The food bar, a whole number; 20 is full.
arg: saturation? | number | Players only. The hidden food buffer (vanilla goes up to the food level).
arg: exhaustion? | number | Players only. The hidden hunger counter (at 4 it costs a point).
arg: xp? | number | Players only. XP points inside the current level, as /xp set ... points: kept between 0 and what the level needs.
arg: xp_level? | number | Players only. The XP level, as /xp set ... levels.
arg: display_data? | table | Display entities only (text_display, item_display, block_display). What it shows, how big, turned, lit, animated: see display_data. Only the entries given change.
arg: baby? | boolean | Mobs that have babies only. true: a baby; false: grown up.
arg: scoreboard_tags? | list of text | Its scoreboard tags, all at once (the old ones go): { "red_team", "boss" }. No spaces in a tag, at most 1024.
arg: equipment? | table | Entities with health only. Slots to fill, by vanilla's names (mainhand, offhand, head, chest, legs, feet, body, saddle): an item_stack, an item_type, item text ("diamond_helmet") or false to empty it. Slots not given stay.
arg: attributes? | table | Entities with health only. By attribute id ("scale", "movement_speed", ...; an id it doesn't have is ignored): a number sets the base value, as /attribute ... base set; or { base = number, add_modifier = { id = "my:boost", amount = number, operation = "add_value" (default) | "add_multiplied_base" | "add_multiplied_total" } or a list of them, remove_modifier = id or list of ids, modifiers = list (replaces all modifiers vanilla saves; entries with saved = false are skipped) }. value and default are read only and ignored, so entity.attributes goes back in as it is. Modifiers added here are saved with the entity until removed.
arg: components? | table | Vanilla's entity components, by id ("minecraft:wolf/variant" or "wolf/variant"), in vanilla's own shape. One this entity doesn't take is ignored; an id vanilla doesn't have is an error. Each one is also its own field (below), which is easier to write.
note: Every vanilla entity component is also its own field (variant, sound_variant, collar, color, size, pattern, base_color, pattern_color, profile, ...: the fields after memories, generated from the game). Values as vanilla takes them, with short ids ("pale" for "minecraft:pale") and a list of what's allowed in the error. profile takes a player (online: the player's skin), a name or UUID text (vanilla looks the skin up), a texture or a texture link, or { name = , id = , textures = texture, texture = , cape = , elytra = (resource pack textures), model = "wide" | "slim" }.
arg: memories? | table | Entities with health only. The memories vanilla saves (see entity.memories): name = value, { value = , ticks_left = number } for one that runs out, or false to forget it. Positions take a global_pos, a location or a block; who (angry_at, liked_player, ...) takes an entity, a player or UUID text. A memory its brain doesn't have is ignored.
arg: gamemode? | text | Players only. "survival", "creative", "adventure" or "spectator", as /gamemode.
arg: flying? | boolean | Players only. Starts or stops flying (only works while can_fly).
arg: can_fly? | boolean | Players only. May fly (false also stops flying).
arg: fly_speed? | number | Players only. Flying speed; vanilla's default 0.05.
arg: cursor_item? | item_stack · text · false | Players only. The item on the mouse in an open inventory; false: none.
arg: held_slot? | number | Players only. The hotbar slot they hold, 0 to 8.
arg: tab_name? | text · text_component · false | Players only. Their name in everyone's tab list; false: the normal name.
arg: shown_commands? | list of text · false | Players only. The only commands their game shows, by first word ({ "lobby", "spawn" }; a namespaced one as "minecraft:tp"); false: all again. Hiding is not blocking: see allowed_commands. Kept until they quit (a reload keeps it).
arg: allowed_commands? | list of text · false | Players only. The only commands they may run, by first word; any other is stopped before it runs and answered with vanilla's own unknown-command error. false: all again. Kept until they quit (a reload keeps it).
arg: data? | table | Not client_entities. Keys to put into its saved data (entity.data): each key given gets its value, every other key stays. data = { npc = "to_lucky" } is entity.data.npc = "to_lucky". To remove a key: entity.data.key = nil; to start over: entity.data = { }. On a player also while offline, when data is the only field.
returns: boolean · number (entity = : false if the entity is gone; entities = : how many were changed)
try: /lullaby run modify_entity{ entity = me, velocity = vec3(0, 1.5, 0), glowing = true }
example:
  -- throw entity up and towards player
  modify_entity{ entity = entity, velocity = (player.pos - entity.pos):normalize() * 0.5 + vec3(0, 0.5, 0) }
  -- a boss with 100 hearts, all full
  modify_entity{ entity = boss, max_health = 200, health = 200 }
  -- freeze a mob in place and put out the fire
  modify_entity{ entity = mob, ai = false, fire_time = 0 }
  -- a glowing boss that never despawns
  modify_entity{ entity = boss, custom_name = { text = "Boss", color = "red" }, custom_name_visible = true, glowing = true, persistent = true }
  -- a full food bar
  modify_entity{ entity = player, food = 20, saturation = 5 }
  -- grow a display to twice its size over one second, smoothly on screen
  modify_entity{ entity = sign, display_data = { transformation = { scale = vec3(2, 2, 2) }, interpolation = { duration = 20, start = 0 } } }
expert: Thread | main thread, like every script
expert: Cost | 5–30 µs (guess, not measured)
expert: Under the hood | one Lua → Java call; health: vanilla setHealth; max_health: the attribute's base value; absorption: vanilla keeps it under the max_absorption attribute (0 unless an effect raises it), so Lullaby raises that attribute's base just enough first; velocity: vanilla setDeltaMovement plus the flag knockback sets (markHurt), so every client gets it, the pushed player's own too; the other fields are vanilla's own setters (setCustomName, setGlowingTag, setNoGravity, setPermanentlyInvulnerable, setInvisible, setRemainingFireTicks, setTicksFrozen, setNoAi, Mob.setTarget, NeutralMob.startPersistentAngerTimer / stopBeingAngry, FoodData, setExperiencePoints, setExperienceLevels, ...); the client gets the change the way vanilla sends it; a client_entity's viewers get one bundle with only the changed values (nms/ClientEntities.java)
expert: Can fail | an unknown field (the error lists the ones it takes), nothing to change, a value of the wrong kind, absorption below 0, a target that is gone or not living (a field the entity doesn't have is ignored, no error)
expert: Reload | changes stay
expert: Time limit | checked: it calls into the game, so a script over script_time_limit stops here with the normal red error
status: unconfirmed
]]
function lib.modify_entity(a)
	if type(a) ~= "table" or a.entities == nil then return modify_one(a) end
	-- each entity gets its own copy of data (core.lua I.each runs modify_one once per entity)
	return I.each(a, "modify_entity{}", "entity", "entities", MODIFY_KINDS, function(b) return modify_one(b, copy) end, 2)
end
modify_one = function(a, copies)
	if type(a) == "table" and kind_of[a.entity] == "block_part" then return I.block_part_modify(a) end -- blocks.lua
	local t = entity_action("modify_entity", a, "modify_entity{ entity = mob, ai = false }")
	local target = a.target
	if target ~= nil and target ~= false then
		local kind = kind_of[target]
		-- FORMAT: modify_entity{} target that isn't an entity, a player or false
		if kind ~= "entity" and kind ~= "player" then
			error("modify_entity{}: target must be an entity, a player or false, got " .. I.type_name(target), 2)
		end
		t.target = slot_of[target]
	end
	local data = a.data
	if data == nil then return J.entity_modify(I.wire(I.entity_values(t))) end
	check_data("modify_entity{}", data, 2)
	local e = a.entity
	local kind = kind_of[e]
	-- the other fields first (Java checks them all before it changes anything); only data: nothing for Java
	local others = false
	for key in raw_next, t do
		if key ~= "entity" and key ~= "data" then others = true; break end
	end
	local ok
	if others then ok = J.entity_modify(I.wire(I.entity_values(t))) else ok = kind == "player" or e.alive == true end
	-- a client_entity has no saved data: ignored, like any field an entity doesn't have
	if not ok or kind == "client_entity" then return ok end
	if kind == "entity" and not e.alive then return false end
	merge_data(e, kind == "player", data, copies, 2)
	return true
end

local teleport_one -- the one-target action, below lib.teleport (the doc block must sit right above lib.teleport)
-- entity = e or entities = { ... } (core.lua I.each)
--[[doc
name: teleport{ }
kind: doing
group: Entities
words: tp move warp location place world travel
syntax: teleport{ entity = entity | player | client_entity | entities = { ... }, location = location }   teleport{ entity = player, world = world | text }
lead: Teleports an entity or an online player, as /tp does, also into another world: its fall speed is reset unless it is gliding, and a mob stops walking its path. A client_entity moves on its viewers' screens; a display glides there over its display_data teleport_duration.
arg: entity / entities | entity · player · client_entity · list of those | What to teleport: one, or a list (exactly one of the two).
arg: location? | location | Where to, with the direction it then looks (yaw, pitch). Give location or world.
arg: world? | world · text | Instead of a location: into this world, where its register_world{ } sends players: its forced_spawn, else (a player) where they last were in that world, else the world's spawn.
returns: boolean · number (entity = : false if the entity is gone or the teleport was refused, for example by another plugin; entities = : how many were teleported)
try: /lullaby run teleport{ entity = me, location = location(world("overworld"), vec3(0.5, 64, 0.5), yaw_pitch(90, 0)) }
example:
  teleport{ entity = player, location = location(world("overworld"), vec3(0.5, 64, 0.5), yaw_pitch(90, 0)) }
  teleport{ entity = player, world = "survival" }
expert: Thread | main thread, like every script
expert: Cost | 5–30 µs, into another world more (guess, not measured)
expert: Under the hood | one Lua → Java call; vanilla teleportTo, the same steps as /tp
expert: Can fail | an unknown field, neither or both of location and world, location not a location, a world that isn't loaded, a location outside the world (/tp refuses it too) or in a world that isn't loaded
expert: Reload | changes stay
expert: Time limit | checked: it calls into the game, so a script over script_time_limit stops here with the normal red error
status: unconfirmed
]]
function lib.teleport(a)
	return I.each(a, "teleport{}", "entity", "entities", { entity = true, player = true, client_entity = true }, teleport_one, 2)
end
teleport_one = function(a)
	local t = entity_action("teleport", a, "teleport{ entity = player, location = place }")
	if a.world ~= nil then
		local w = kind_of[a.world] == "world" and a.world or type(a.world) == "string" and lib.world(a.world) or nil
		-- FORMAT: teleport{} world that is not a loaded world
		if not w then error("teleport{}: world must be a loaded world or its name, got " .. (type(a.world) == "string"
			and "\"" .. a.world .. "\" (not loaded)" or I.type_name(a.world)), 2) end
		t.world = slot_of[w]
	end
	local l = a.location
	if l ~= nil then
		-- FORMAT: teleport{} location of the wrong kind
		if I.type_name(l) ~= "location" then error("teleport{}: location must be a location, got " .. I.type_name(l), 2) end
		local pos, rot = l[2], l[3]
		t.location = { slot_of[l[1]], pos[1], pos[2], pos[3], rot[1], rot[2] }
	end
	return J.entity_teleport(I.wire(t))
end

local remove_entity_one -- the one-target action, below lib.remove_entity (the doc block must sit right above lib.remove_entity)
-- entity = e or entities = { ... } (core.lua I.each)
--[[doc
name: remove_entity{ }
kind: doing
group: Entities
words: remove delete despawn kill discard destroy clear hide
syntax: remove_entity{ entity = entity | client_entity | entities = { ... } }
lead: Removes an entity from the world, as if it had never been there: no death, no drops, no death event. A client_entity disappears from every viewer's screen. Players can't be removed.
arg: entity / entities | entity · client_entity · list of those | What to remove: one, or a list (exactly one of the two).
returns: boolean · number (entity = : false if it was gone already; entities = : how many were removed)
example:
  remove_entity{ entity = zombie }
expert: Thread | main thread, like every script
expert: Cost | 2–20 µs (guess, not measured)
expert: Under the hood | one Lua → Java call; vanilla Entity.discard (Paper's EntityRemoveEvent with cause PLUGIN); a client_entity: packet Remove Entities (play, clientbound) to its online viewers
expert: Can fail | an unknown field, entity not an entity or client_entity, a player
expert: Reload | a removed entity stays removed
expert: Time limit | checked: it calls into the game, so a script over script_time_limit stops here with the normal red error
status: unconfirmed
]]
function lib.remove_entity(a)
	return I.each(a, "remove_entity{}", "entity", "entities", { entity = true, client_entity = true }, remove_entity_one, 2)
end
remove_entity_one = function(a)
	local t = entity_action("remove_entity", a, "remove_entity{ entity = e }")
	-- FORMAT: remove_entity{} of a player
	if kind_of[a.entity] == "player" then error("remove_entity{}: players can't be removed", 2) end
	return J.entity_remove(I.wire(t))
end

-- ---------------------------------------------------------------------------------------------------------------
-- Blueprints (a value: an entity to make; summon{ } and clientside_summon{ } make it)
-- ---------------------------------------------------------------------------------------------------------------

-- A blueprint keeps its fields in a private table (bp_fields), never on the object, so it can't be changed. Reading a
-- field gives a copy of tables (display_data, a component) and item stacks, so changing what you read doesn't change
-- the blueprint either.
local bp_fields = setmetatable({}, WEAK_KEYS) -- blueprint -> { type = , field = value, ... }
-- data (saved data) is Lua's own, so it isn't in Java's list: blueprint{ }, summon{ } and entity.blueprint add it here.
local BP_KNOWN = { type = true, data = true }
for i = 1, #BLUEPRINT_FIELDS do BP_KNOWN[BLUEPRINT_FIELDS[i]] = true end
local BP_HAS = "type, data, " .. concat(BLUEPRINT_FIELDS, ", ")
-- A blueprint's fields (blocks.lua: register_block{ entity = b } sends them to Java). nil for anything else.
function I.blueprint_fields(b)
	return bp_fields[b]
end

-- A copy that can't change the original: plain tables and components are copied deeply, item stacks copied; values
-- (vec3, quaternion, block_state, ...) can't change anyway and stay as they are.
copy = function(v)
	if type(v) ~= "table" then return v end
	local meta = meta_of(v)
	local kind = meta and I.kind_by_meta[meta]
	if kind == "item_stack" then return lib.item_stack(v) end
	if meta ~= nil and kind ~= "text_component" then return v end
	local t = {}
	for key, value in raw_next, v do t[key] = copy(value) end
	return setmetatable(t, meta)
end

-- == for blueprints: plain tables and components by content, everything else with ==.
local function same(a, b)
	if a == b then return true end
	if type(a) ~= "table" or type(b) ~= "table" then return false end
	local meta = meta_of(a)
	if meta ~= meta_of(b) or (meta ~= nil and I.kind_by_meta[meta] ~= "text_component") then return false end
	for key, value in raw_next, a do if not same(value, rawget(b, key)) then return false end end
	for key in raw_next, b do if rawget(a, key) == nil then return false end end
	return true
end

local BLUEPRINT = {
	__index = function(b, key)
		if BP_KNOWN[key] then return copy(bp_fields[b][key]) end
		I.no_field("blueprint", key, BP_HAS, 2)
	end,
	-- FORMAT: a blueprint field assigned
	__newindex = function(_, key)
		error("blueprints can't be changed (." .. tostring(key) .. "): make a new one: blueprint{ from = b, "
			.. tostring(key) .. " = ... }", 2)
	end,
	__tostring = function(b) return "blueprint " .. (bp_fields[b].type:gsub("^minecraft:", "")) end, -- FORMAT
	__eq = function(a, b)
		if meta_of(a) ~= meta_of(b) then return false end
		return same(bp_fields[a], bp_fields[b])
	end,
	__metatable = false,
}
I.kind_by_meta[BLUEPRINT] = "blueprint"

local function new_blueprint(t)
	local b = setmetatable({}, BLUEPRINT)
	bp_fields[b] = t
	return b
end

-- entity.blueprint: the type and every blueprint field, read like a script reads them (nil for a gone entity).
function blueprint_of(o)
	local entity_type = o.type
	if entity_type == nil then return nil end
	local t = { type = entity_type }
	for i = 1, #BLUEPRINT_FIELDS do
		local name = BLUEPRINT_FIELDS[i]
		t[name] = o[name]
	end
	-- a real entity's saved data comes along (a copy; none: no data field); a client_entity has none
	if kind_of[o] == "entity" then
		local d = I.entity_data(o, false, 3)
		if raw_next(d) ~= nil then t.data = copy(d) end
	end
	return new_blueprint(t)
end

--[[doc
name: blueprint{ }
kind: reading
group: Entities
words: template prefab copy clone entity spawn make prototype preset
syntax: blueprint{ type = text, health = number, glowing = boolean, display_data = table, ... } → blueprint   blueprint{ from = blueprint, ... } → blueprint   entity.blueprint → blueprint
lead: An entity to make, as a value: its type and the same fields modify_entity{ } takes. Make it with summon{ } (a real entity) or clientside_summon{ } (only some players see it), as often as you like. Everything is checked here, so a wrong field shows on this line, not later. A blueprint can't be changed: blueprint{ from = b, glowing = true } makes a new one from b with glowing changed. entity.blueprint copies an existing entity (not players).
arg: type | text | Needed (unless from is given). The entity id, as /summon takes it: "zombie", "minecraft:text_display", or a new kind of register_entity{ } ("lullaby:wanderer"; declared above this line while loading). Players and the few kinds /summon can't make (fishing bobbers, ...) are refused.
arg: from? | blueprint | Starts from this blueprint; the other fields given change it.
arg: (fields)? | any | Any field of modify_entity{ } except target (a blueprint holds no other entities) and the players-only ones that are about their own game (gamemode, flying, can_fly, fly_speed, cursor_item, held_slot, tab_name, shown_commands, allowed_commands): max_health, health, absorption, velocity, custom_name, custom_name_visible, glowing, silent, gravity, invulnerable, persistent, visible, collidable, fire_time, freeze_time, fall_distance, no_damage_time, air, ai, aware, can_pickup_items, angry, left_handed, food, saturation, exhaustion, xp, xp_level, display_data, baby, scoreboard_tags, equipment, data. A field the type doesn't have is ignored.
arg: data? | table | Saved data the entity starts with (entity.data), put in by summon{ } after the spawn events. Each entity gets its own copy. entity.blueprint carries the entity's data too. clientside_summon{ } and register_block{ } entities have no saved data and ignore it.
returns: blueprint
field: type | text | The full id: "minecraft:zombie".
field: (fields) | any · nil | Each field as it was given (nil if not): bp.glowing, bp.display_data. Tables and item stacks you read are your own copies.
example:
  local popup = blueprint{
    type = "text_display",
    display_data = { billboard = "center", text = { text = { text = "+10 coins", color = "gold" }, background = 0 } },
  }
  local big = blueprint{ from = popup, display_data = { transformation = { scale = vec3(2, 2, 2) } } }
  -- a copy of a mob, made again somewhere else
  local twin = summon{ blueprint = mob.blueprint, location = place }
expert: Thread | main thread, like every script
expert: Cost | blueprint{ }: 20–200 µs (vanilla makes a throwaway entity to check the fields on; guess, not measured); entity.blueprint: 30–150 µs (one read per field); reading a field: plain Lua
expert: Under the hood | nms/Entities.java blueprintCheck: vanilla EntityType.create (never added to a world) and the same checks as modify_entity{ }; the blueprint itself is a plain Lua value, summon{ } sends its fields again
expert: Can fail | no type, an unknown or unmakeable type, an unknown field (the error lists the ones it takes), a value of the wrong kind, target (not in blueprints)
expert: Reload | blueprints are plain Lua values: they go with the Lua state
expert: Time limit | checked: it calls into the game, so a script over script_time_limit stops here with the normal red error
status: unconfirmed
]]
function lib.blueprint(a)
	-- FORMAT: blueprint without { }
	if type(a) ~= "table" or meta_of(a) ~= nil then
		error("blueprint needs { }: blueprint{ type = \"zombie\", glowing = true }", 2)
	end
	local t = {}
	local from = a.from
	if from ~= nil then
		-- FORMAT: blueprint from that is no blueprint
		if meta_of(from) ~= BLUEPRINT then error("blueprint{}: from must be a blueprint, got " .. I.type_name(from), 2) end
		for key, value in raw_next, bp_fields[from] do t[key] = value end
	end
	for key, value in raw_next, a do
		if key ~= "from" then t[key] = value end
	end
	if a.data ~= nil then check_data("blueprint{}", a.data, 2) end
	-- Java checks the type and every field (also unknown names) and gives the full id back
	t.type = J.blueprint_check(I.wire(I.entity_values(t)))
	for key, value in raw_next, t do t[key] = copy(value) end -- its own copies: the script's tables may change later
	return new_blueprint(t)
end

-- summon{ } and clientside_summon{ }: the wire table with the blueprint's fields (the given ones win), the type, and
-- the location as { world slot, x, y, z, yaw, pitch }. level 3: the script line (spawn_table <- the action <- script).
local function spawn_table(a, name, example)
	-- FORMAT: summon without { }
	if type(a) ~= "table" then error(name .. " needs { }: " .. example, 3) end
	local b = a.blueprint
	-- FORMAT: summon with both or neither of blueprint and type
	if (b == nil) == (a.type == nil) then error(name .. "{}: give blueprint = b or type = \"zombie\" (one of them)", 3) end
	local t = {}
	if b ~= nil then
		-- FORMAT: summon blueprint that is no blueprint
		if meta_of(b) ~= BLUEPRINT then error(name .. "{}: blueprint must be a blueprint, got " .. I.type_name(b), 3) end
		for key, value in raw_next, bp_fields[b] do t[key] = value end
	end
	for key, value in raw_next, a do
		if key ~= "blueprint" then t[key] = value end
	end
	local l = a.location
	if l ~= nil then
		-- FORMAT: summon location of the wrong kind
		if I.type_name(l) ~= "location" then error(name .. "{}: location must be a location, got " .. I.type_name(l), 3) end
		local pos, rot = l[2], l[3]
		t.location = { slot_of[l[1]], pos[1], pos[2], pos[3], rot[1], rot[2] }
	end
	return t
end

--[[doc
name: summon{ }
kind: doing
group: Entities
words: spawn create make mob entity place new
syntax: summon{ blueprint = blueprint | type = text, location = location, ...fields } → entity | nil
lead: Makes a real entity, as /summon does: a mob gets vanilla's random spawn setup (equipment, baby or not, ...), then the blueprint's fields, then it enters the world and Paper's spawn events fire (your own on{ "CreatureSpawnEvent", ... } handlers run inside summon{ }). Give a blueprint or just a type. Any field of blueprint{ } may be given here too; it wins over the blueprint's.
arg: blueprint / type | blueprint · text | Needed, one of the two: what to make. type is an entity id like "zombie", or a new kind of register_entity{ } like "lullaby:wanderer" (a real entity of its carrier, with the kind's brain and motor).
arg: location | location | Where, and which way it looks.
arg: (fields)? | any | Any field of blueprint{ } (modify_entity{ }'s fields except target). A field the type doesn't have is ignored.
arg: data? | table | Saved data it starts with (entity.data), a copy. Given here it replaces the blueprint's data. It goes in after the spawn events, so keys a CreatureSpawnEvent handler put in stay unless data names them too.
returns: entity · nil (nil if the spawn was refused: a plugin or event cancelled it, or the world is on peaceful and the mob is hostile)
try: /lullaby run summon{ type = "iron_golem", location = location(world("overworld"), vec3(0.5, 64, 0.5), yaw_pitch(90, 0)), custom_name = "Guard", custom_name_visible = true }
example:
  summon{ type = "iron_golem", location = location(world("overworld"), vec3(0.5, 64, 0.5), yaw_pitch(90, 0)), custom_name = "Guard", persistent = true }
expert: Thread | main thread, like every script
expert: Cost | 30–300 µs, more for mobs with much setup (guess, not measured)
expert: Under the hood | one Lua → Java call; vanilla EntityType.create, Mob.finalizeSpawn (as /summon), the changes of modify_entity{ }, ServerLevel.tryAddFreshEntityWithPassengers with spawn reason CUSTOM
expert: Can fail | both or neither of blueprint and type, an unknown or unmakeable type, no location, a location outside the world or in a world that isn't loaded, an unknown field, a value of the wrong kind
expert: Reload | the entity stays (it is a real entity)
expert: Time limit | checked: it calls into the game, so a script over script_time_limit stops here with the normal red error
status: unconfirmed
]]
function lib.summon(a)
	local t = spawn_table(a, "summon", "summon{ type = \"zombie\", location = place }")
	local data = t.data
	if data ~= nil then check_data("summon{}", data, 2) end
	local e = I.from_java(J.entity_summon(I.wire(I.entity_values(t))))
	-- after the spawn events (their handlers may have put data in already: it stays unless data names the key)
	if e ~= nil and data ~= nil and e.alive then
		merge_data(e, false, data, copy, 2)
		I.entity_data_write_now(e.uuid) -- into the entity at once (data.lua says why)
	end
	return e
end

--[[doc
name: register_entity{ }
kind: doing
group: Entities
words: custom entity new mob kind npc ai brain goals pathfinding motor navigation mannequin carrier behave behaviour wander pig villager
syntax: register_entity{ id = text, from = text, carrier = text, brain = text | { base = text, goals = { [key] = false | { ... } }, target_goals = { ... } }, motor = { ... } }
lead: Declares a kind of entity: what every one of them is. A new kind has its own id ("lullaby:wanderer") and is made with summon{ type = "lullaby:wanderer" } or a blueprint of that type; it is a real entity of its carrier, saved as the carrier (removing Lullaby leaves a plain carrier). A vanilla id ("pig") changes every entity of that type. How one of them starts (name, health, equipment) is a blueprint{ }, not part of the kind. Every brain and motor field is vanilla's own: its goals and its settable values, by vanilla's names.
arg: id | text | "namespace:name" for a new kind; a vanilla id ("pig", "mannequin") to change every entity of that type.
arg: from? | text | Starts from a kind declared above (its carrier, brain and motor); the fields given here change it. A brain table without base adds its edits after the parent's.
arg: carrier? | text | New kinds only (needed unless from gives it): the vanilla entity it really is, like "mannequin" or "pig". Its own behaviour stays (a pig carrier breeds, takes saddles); the brain decides how it moves.
arg: brain? | text · table | What it decides to do: vanilla's goals of a mob. Text: that mob's brain as it is ("pig"). A table: the fields brain.base, brain.goals and brain.target_goals below. A mob carrier takes only its own type's brain so far; a mannequin carrier takes any mob's.
arg: brain.base? | text | The mob whose goals it starts from, as that mob gets them from vanilla ("pig"). Default: a mob carrier's own type; a mannequin needs it (or from = gives it).
arg: brain.goals? | table | What to do (vanilla's goalSelector): one map from goal key to false or a table. A key the base has: false removes it, a table changes it (priority = and the goal's settings under Change on the vanilla goals page). A key it doesn't have: added, with priority = (a lower number wins; default 0) and exactly one of the goal's ways under Add. Keys are vanilla's goal class names, "minecraft:" may be left out: "minecraft:panic_goal"; two goals of one kind in the base are told apart by their items ("minecraft:tempt_goal (carrot, potato, beetroot)") or their order ("#2"), and "#2" after a goal the base has once adds a second one. A wrong key lists the keys the brain has. Every goal and its settings: the vanilla goals page.
arg: brain.target_goals? | table | Whom to attack (vanilla's targetSelector): the same map as brain.goals, with the target goals ("minecraft:hurt_by_target_goal", "minecraft:nearest_attackable_target_goal", ...).
arg: motor? | table | How it gets where the brain wants: vanilla's settable path finding values, the fields motor.can_open_doors to motor.required_path_length below. Not given: vanilla's own for the brain's base. How far a mannequin's head turns before its body follows can't be set: each player's game turns the body by itself with vanilla's own value (the server never sends a body turn).
arg: motor.can_open_doors? | boolean | Paths may lead through closed wooden doors. Opening them is a goal ("minecraft:open_door_goal").
arg: motor.can_pass_doors? | boolean | Paths may lead through open doors.
arg: motor.can_float? | boolean | Paths may lead through water, swimming on top. Staying up is a goal ("minecraft:float_goal").
arg: motor.can_walk_over_fences? | boolean | Paths may lead over fences (ground walkers only: not for flying or swimming bases).
arg: motor.pathfinding_malus? | table | { [path type] = cost }: what a path through that kind of block costs. -1: never, 0: free, more: avoided (taken only when the way around costs more). Every path type and vanilla's default: the path types page.
arg: motor.max_visited_nodes_multiplier? | number | How many path points a path search may try, times vanilla's own (1 is vanilla's; higher finds longer, twisted paths and costs more).
arg: motor.required_path_length? | number | A path search reaches at least this many blocks (vanilla: 16; the brain base's follow_range wins when it is larger).
returns: nothing
note: Works only while scripts load (at the top of a file); takes effect when the load ends, and a kind used by a blueprint{ } or summon{ } must be declared above it. A reload changes every loaded entity of a changed kind at once; an entity whose kind no script declares anymore is a plain carrier again (its mark stays, so declaring the kind again brings it back).
note: A mannequin is no mob, so it has no goals of its own. With a brain, each one keeps a hidden mob of the brain's base (made by vanilla, never in a world, so nothing sees, saves or hits it; its size is its own type's, so it finds paths for that size: a pig brain may walk the mannequin into 1-block gaps it doesn't fit, a zombie brain fits). Every tick its state goes in (place, motion, body turn, head, water, fire, last damage), vanilla's despawn check and mob AI step run (goals, path finding, move, look and jump controls), and the inputs come out (forward, strafe, jump, speed, walking direction, head). The mannequin's own vanilla physics then moves it, and the hidden mob turns its body as vanilla turns a mob's body (after the walking direction, or after the head while it stands); that body becomes the mannequin's facing, because players' games turn a mannequin's body only after its facing (up to 50 degrees behind). The brain's base gives the speed (its movement_speed attribute) and the ranges (follow_range, tempt_range).
note: Limits of a mannequin's hidden mob: it never despawns (its carrier is what lives in the world), but it idles like its mob: a pig stops strolling after 5 seconds with no player within 32 blocks, as vanilla pigs do; a monster's brain in peaceful is removed by vanilla, and the mannequin stands as a plain one until it loads again. Other mobs can't find it, so goals that look for their own kind (breeding, following parents, herds) find nothing; attacks and item pickup of its goals hit or take as the hidden mob, not as the mannequin. Goals some mobs add outside their own setup (a skeleton's bow goal when it gets a bow) come back when vanilla adds them again.
example:
  -- a mannequin that wanders like a pig, runs when hurt and follows potatoes
  register_entity{
    id = "lullaby:wanderer",
    carrier = "mannequin",
    brain = {
      base = "pig",
      goals = {
        -- pig has these: false removes them
        ["minecraft:breed_goal"] = false,
        ["minecraft:follow_parent_goal"] = false,
        ["minecraft:tempt_goal (carrot_on_a_stick)"] = false,
        -- pig has this: changed
        ["minecraft:tempt_goal (carrot, potato, beetroot)"] = {
          items = "potato",
        },
        -- pig hasn't this: added
        ["minecraft:avoid_entity_goal"] = {
          priority = 2,
          avoid_class = "zombie",
          max_dist = 8,
          walk_speed_modifier = 1,
          sprint_speed_modifier = 1.2,
        },
      },
    },
    motor = {
      can_open_doors = true,
      pathfinding_malus = {
        water = -1,
      },
    },
  }

  -- one of them, with a name
  local tom = blueprint{
    type = "lullaby:wanderer",
    custom_name = "Old Tom",
  }
expert: Thread | main thread, like every script
expert: Cost | declaring: guess 1–20 ms each (vanilla makes a throwaway mob to check the goals on), plus once per server run guess 100–400 ms to read vanilla's goal classes from the server jar (not measured); running: a mannequin with a brain costs about what its base mob's AI costs; a mob carrier costs nothing extra
expert: Under the hood | nms/EntityKinds.java (kinds, the mark in each entity's plugin data, mannequins as Lullaby's own subclass through Mannequin's factory field, the hidden mob and its vanilla Mob.serverAiStep, motor values), nms/Goals.java (vanilla's goal classes found in the server jar with Java's class-file reader, their parameter names from the class files, edits of goalSelector and targetSelector)
expert: Can fail | at load: no id, a minecraft: id that is no vanilla entity, the same id twice, from before its kind, carrier on a vanilla id, a carrier that isn't vanilla, a brain on something that is no mob or mannequin, another mob's brain on a mob carrier, a key that is neither the brain's nor a vanilla goal (the error lists the brain's keys), false for a goal the brain doesn't have, settings that fit none of a goal's ways (the error lists them), a goal that needs another body ("needs a animal body"), an unknown path type, motor path values on a mannequin without a brain; while running: a vanilla goal that throws turns that entity's brain off until the next reload (red error)
expert: Reload | kinds are declared again: every loaded entity of a changed kind changes at once; entities of a kind no script declares anymore are plain carriers until it is declared again
expert: Time limit | not checked: it runs while loading
status: unconfirmed
]]
function lib.register_entity(a)
	-- FORMAT: register_entity without { } or after loading
	if type(a) ~= "table" or meta_of(a) ~= nil then
		error("register_entity{} needs { }: register_entity{ id = \"lullaby:wanderer\", carrier = \"mannequin\" }", 2)
	end
	if not I.loading then error("register_entity{} works only while scripts load (at the top of a file)", 2) end
	J.entity_register(I.wire(a))
end

-- ---------------------------------------------------------------------------------------------------------------
-- Clientside entities (only in the games of their viewers; nms/ClientEntities.java)
-- ---------------------------------------------------------------------------------------------------------------

local client_uuid = setmetatable({}, WEAK_KEYS) -- client_entity -> uuid text

local CLIENT_META = {
	__index = function(c, key)
		if key == "uuid" then return client_uuid[c] end
		if key == "viewers" then
			local list = {}
			for uuid in gmatch(J.client_viewers(slot_of[c]), "[^\n]+") do list[#list + 1] = I.player_by_uuid(uuid) end
			return list
		end
		if key == "blueprint" then return blueprint_of(c) end
		-- FORMAT: client_entity.data
		if key == "data" then
			error("a client_entity has no data: it is in no world, only in its viewers' games (keep your own table, e.g. by its uuid)", 2)
		end
		return entity_field(c, key, "client_entity", CLIENT_HAS)
	end,
	-- FORMAT: a client_entity field assigned with =
	__newindex = function(_, key)
		error("client_entity fields can't be changed with = (." .. tostring(key) .. "): use modify_entity{ entity = c, ... } or teleport{ entity = c, location = ... }", 2)
	end,
	-- FORMAT: a client_entity as text: "client_entity text_display <uuid>", "(gone)" once removed
	__tostring = function(c)
		local t = c.type
		return "client_entity " .. (t and (t:gsub("^minecraft:", "")) or "(gone)") .. " " .. client_uuid[c]
	end,
	__metatable = false,
}
I.object_meta.client_entity = CLIENT_META
I.text_forms[CLIENT_META] = function(c) return client_uuid[c] end

-- The viewers as slots (effects.lua's receivers: offline players and an empty list are fine). Errors at level 4:
-- receivers <- viewers <- clientside_summon <- script (not a tail call, which would drop this level).
local function viewers(a)
	local one, list = I.receivers(a, "clientside_summon{}")
	return one, list
end

--[[doc
name: clientside_summon{ }
kind: doing
group: Entities
words: fake packet client hologram display text floating particle only player visible per-player private
syntax: clientside_summon{ blueprint = blueprint | type = text, location = location, player = player | players = { player, ... }, persist = boolean | { chunks = boolean, worlds = boolean, rejoin = boolean }, lifetime = number, ...fields } → client_entity
lead: Makes an entity that exists only in the games of its viewers: floating text, items and blocks for one player, animated displays, markers. The server has no such entity, so it can't be hit, never moves by itself, touches nothing, and costs the server nothing per tick. Change it with modify_entity{ } and teleport{ } (displays animate smoothly with display_data's interpolation and teleport_duration), play sounds at it with sound{ }, remove it with remove_entity{ }. Viewers who are offline or in another world see nothing (no error); the list stays as given.
arg: blueprint / type | blueprint · text | Needed, one of the two: what to make. type is an entity id like "text_display". Any type /summon can make works; display entities are made for this.
arg: location | location | Where, and which way it looks.
arg: player / players | player · list of player | Who sees it. Exactly one of the two; offline players and an empty list are fine.
arg: persist? | boolean · table | Shows it again when a viewer's game forgot it. A player's game forgets entities by itself in three cases: chunks (the viewer walked away until its chunk unloaded, then came back), worlds (the viewer died and respawned, or changed world and came back), rejoin (the viewer quit and joined again). true: all three; a table picks some ({ chunks = true }); false or missing (default): sent once, gone for good in those cases (cheapest, for short effects).
arg: lifetime? | number | Ticks until Lullaby removes it by itself (20 ticks are a second). Default 12000 (10 minutes); -1: never (until remove_entity{ } or a reload).
arg: (fields)? | any | Any field of blueprint{ }; it wins over the blueprint's. Fields only the server uses (ai, aware, persistent, can_pickup_items, ...) do nothing here.
returns: client_entity
try: /lullaby run clientside_summon{ type = "text_display", location = location(world("overworld"), vec3(0.5, 64, 0.5), yaw_pitch(90, 0)), player = me, lifetime = 100, display_data = { billboard = "center", text = { text = { text = "Only you see this", color = "gold" } } } }
note: /lullaby reload removes every client_entity from every screen. The config's clientside_entity_limit (default 1000000) is the most that may exist at once, for all scripts together; past it clientside_summon{ } is an error.
example:
  clientside_summon{
    type = "text_display", location = location(world("overworld"), vec3(0.5, 64, 0.5), yaw_pitch(90, 0)), player = player, lifetime = 40,
    display_data = { billboard = "center", text = { text = { text = "+10 coins", color = "gold" } } },
  }
expert: Thread | main thread, like every script
expert: Cost | 20–200 µs to make (guess, not measured); per tick nothing; the server keeps one vanilla entity per client_entity in memory (about 1–3 KB, guess)
expert: Under the hood | nms/ClientEntities.java: a vanilla entity made with EntityType.create and never added to a world; vanilla's own spawn packets (ServerEntity.sendPairingData: Spawn Entity, Set Entity Metadata, ...), later only the changed metadata (SynchedEntityData.packDirty), Teleport Entity, Remove Entities (play, clientbound); persist listens to PlayerChunkLoadEvent, PlayerPostRespawnEvent, PlayerChangedWorldEvent and PlayerJoinEvent, only while a client_entity persists
expert: Can fail | both or neither of blueprint and type, an unknown or unmakeable type, no location, a location outside the world or in a world that isn't loaded, neither player nor players, a lifetime that is not -1 or at least 1, the config's clientside_entity_limit, an unknown field, a value of the wrong kind
expert: Reload | every client_entity is removed from every screen
expert: Time limit | checked: it calls into the game, so a script over script_time_limit stops here with the normal red error
status: unconfirmed
]]
function lib.clientside_summon(a)
	local t = spawn_table(a, "clientside_summon",
		"clientside_summon{ type = \"text_display\", location = place, player = player }")
	t.player, t.players = viewers(a)
	local uuid, slot = J.client_summon(I.wire(I.entity_values(t)), I.config.clientside_entity_limit or -1)
	local c = setmetatable({}, CLIENT_META)
	client_uuid[c] = uuid
	kind_of[c] = "client_entity"
	I.give_slot(c, slot)
	return c
end

--[[doc
id: client_entity
name: client_entity
kind: type
group: Entities
words: fake clientside hologram display packet
syntax: client.uuid   client.type   client.alive   client.pos   client.viewers   client.display_data   ...
lead: An entity only some players see, from clientside_summon{ }. It reads like an entity (every field of entity( ): pos, custom_name, glowing, display_data, ...), giving what the server last sent its viewers. modify_entity{ }, teleport{ }, remove_entity{ } and sound{ } take it. After remove_entity{ }, the end of its lifetime or a reload, alive is false and the other fields read nil (uuid stays); changing it then does nothing and returns false.
is: entity
field: viewers | list of player | Who sees it: the players given to clientside_summon{ } (also those offline now).
field: data | error | An error: it is in no world, so it has no saved data.
note: It is in no world: no events fire for it, chunks don't list it, entity( uuid ) doesn't find it, and real mobs can't target it (target = it is an error). Keep the object you got back.
expert: Java object | a ClientEntities.Fake in a slot: the vanilla entity (never in a world), its viewers, persist, lifetime
expert: Stays valid | until removed (remove_entity{ }, its lifetime, a reload); then alive is false
expert: Compare | == is the same object (each exists once)
expert: Cost | a field read 1–5 µs (guess, not measured)
status: unconfirmed
]]

--[[doc
id: display_data
name: display_data
kind: type
group: Entities
words: display text item block hologram transformation scale rotation translation interpolate interpolation animate billboard brightness glow shadow
syntax: display_data = { transformation = { ... }, interpolation = { ... }, teleport_duration = , billboard = , brightness = , view_range = , shadow = { ... }, size = { ... }, glow_color = , text = { ... }, item = { ... }, block_state = }
lead: Everything a display entity (text_display, item_display, block_display) shows, as one table: modify_entity{ display_data = ... }, blueprint{ display_data = ... }, summon{ }, clientside_summon{ }, and entity.display_data reads it back in the same shape. Every entry is optional and changes only itself: display_data = { transformation = { scale = v } } keeps the rotation. An entry the display doesn't have (text on a block display) is ignored. Names are vanilla's own (as in the display's NBT), with the parts that belong together in inner tables.
field: transformation | table | Moves, turns and scales the shown thing around the entity's position, without moving the entity: { translation = vec3 (offset), left_rotation = quaternion, scale = vec3, right_rotation = quaternion (applied before scale; left after) }. Defaults: no offset, no turn, scale 1.
field: interpolation | table | Animates a transformation change on screen: { duration = ticks it takes, start = ticks from now it begins (0: at once) }. Give start every time an animation should begin (even the same number: each start begins anew), with the new transformation in the same call.
field: teleport_duration | number | Ticks a teleport{ } takes on screen (0 to 59): the display glides there. Default 0 (jumps).
field: billboard | text | Which way it faces: "fixed" (its own rotation, default), "vertical" (turns left and right to the viewer), "horizontal", "center" (always faces the viewer).
field: brightness | table · false | Its own light: { block = 0 to 15, sky = 0 to 15 } (both needed); false: the world's light (default).
field: view_range | number | How far it is drawn, times the normal entity distance. Default 1.
field: shadow | table | { radius = blocks, strength = 0 to 1 }. Default no shadow.
field: size | table | { width = , height = } of its culling box: it isn't drawn when that box is off screen. 0 (default): never culled.
field: glow_color | color · false | The color of its glowing outline (with glowing = true): color("red"), color("#ff8800"), or one RGB number (0xFF0000 is red); its alpha is ignored. Reads back as a color. false: the team color (default).
field: text | table | Text displays: { text = text or text_component (what it shows, literal), line_width = pixels before a line breaks (default 200), background = color or ARGB number (color("#00000040") or 0x40000000 is vanilla's see-through black; 0: none; reads back as a color), opacity = 0 to 255 (255 default), shadow = boolean, see_through = boolean (seen through blocks), default_background = boolean (the chat's background), alignment = "center" | "left" | "right" }.
field: item | table | Item displays: { item = item_stack, item_type or item text ("diamond_sword[damage=5]"), display = how it is held: "none" (default), "thirdperson_lefthand", "thirdperson_righthand", "firstperson_lefthand", "firstperson_righthand", "head", "gui", "ground", "fixed" }.
field: block_state | block_state · text | Block displays: the block it shows ("oak_stairs[facing=east]").
example:
  modify_entity{ entity = sign, display_data = {
    transformation = {
      translation    = vec3(0, 0.5, 0),
      scale          = vec3(2, 2, 2),
      left_rotation  = quaternion.from_axis_angle(vec3(0, 1, 0), 90),
      right_rotation = quaternion(0, 0, 0, 1),
    },
    interpolation     = { duration = 20, start = 0 },
    teleport_duration = 3,
    billboard         = "center",
    brightness        = { block = 15, sky = 15 },
    view_range        = 1.5,
    shadow            = { radius = 0.5, strength = 1 },
    size              = { width = 0, height = 0 },
    glow_color        = color("#ff00ff"),
    text = {
      text = { text = "Hello", color = "gold", bold = true },
      line_width = 200, background = 0x40000000, opacity = 255,
      shadow = true, see_through = false, default_background = false, alignment = "center",
    },
    item        = { item = "minecraft:diamond_sword", display = "fixed" }, -- item displays only
    block_state = "minecraft:oak_stairs[facing=east]",                    -- block displays only
  } }
expert: Java object | none kept: read from the display entity's data each time (entity.display_data is your own table)
expert: Stays valid | always (a copy)
expert: Compare | a plain table: compare its entries
expert: Cost | reading 10–50 µs, changing 5–40 µs (guess, not measured)
status: unconfirmed
]]

-- ---------------------------------------------------------------------------------------------------------------
-- Damage (a value: what hurt an entity; vanilla DamageSource)
-- ---------------------------------------------------------------------------------------------------------------

local DAMAGE = I.value_type("damage", { "type", "direct", "causing", "pos" }, {})
-- FORMAT: a damage as text
DAMAGE.__tostring = function(d) return "damage " .. d[1] end

--[[doc
id: damage
name: damage
kind: type
group: Entities
words: hurt attack cause source killer
syntax: damage.type   damage.direct   damage.causing   damage.pos
lead: What hurt an entity (vanilla's damage source), from events: event.damage_source in EntityDamageEvent, EntityDeathEvent, ... A value: your own copy, it can't be changed.
field: type | text | The damage type's id: "minecraft:player_attack", "minecraft:fall", "minecraft:arrow", ...
field: direct | entity · player · nil | What hit: the arrow, the zombie; nil if nothing did (falling, fire, ...).
field: causing | entity · player · nil | Who is behind it: the player who shot the arrow; nil if no one.
field: pos | vec3 · nil | Where it came from, when it has its own place (an explosion, a bed); nil otherwise.
expert: Java object | none kept: a plain Lua table with its fields
expert: Stays valid | always (a copy); direct and causing are entity objects and may be gone later
expert: Compare | == compares type, direct, causing and pos
expert: Cost | made when the event field is read: 2–10 µs (guess, not measured)
status: unconfirmed
]]
function I.new_damage(type_id, direct, causing, pos) return setmetatable({ type_id, direct, causing, pos }, DAMAGE) end

-- ---------------------------------------------------------------------------------------------------------------
-- texture: a skin (and cape) as Mojang's "textures" property, base64 text (nms/Textures.java)
-- ---------------------------------------------------------------------------------------------------------------

local TEXTURE = {}
local texture_text = setmetatable({}, WEAK_KEYS) -- texture -> its base64 text
local TEXTURE_FIELDS = { timestamp = true, profile_id = true, profile_name = true, signature_required = true, textures = true }
TEXTURE.__index = function(t, key)
	-- FORMAT: a texture field that doesn't exist
	if not TEXTURE_FIELDS[key] then I.no_field("texture", key, "timestamp, profile_id, profile_name, signature_required, textures", 2) end
	return I.from_java(J.texture_table(texture_text[t]))[key] -- a new table each read: your own copy
end
TEXTURE.__newindex = function(_, key)
	-- FORMAT: a texture field assigned
	error("textures can't be changed (." .. tostring(key) .. "): make a new one with texture{ } or texture( )", 2)
end
TEXTURE.__tostring = function(t) return texture_text[t] end -- the base64 text, as vanilla and Mojang write it
TEXTURE.__eq = function(a, b) return texture_text[a] == texture_text[b] end
I.TEXTURE_META = TEXTURE
I.add_string_field(TEXTURE) -- t.string (core.lua)
I.kind_of_texture = function(v) return meta_of(v) == TEXTURE end
I.wire_swap = I.wire_swap or {}
I.wire_swap[TEXTURE] = function(t) return texture_text[t] end -- on the wire a texture is its base64 text

function I.new_texture(base64)
	local t = setmetatable({}, TEXTURE)
	texture_text[t] = base64
	return t
end

local function texture_part(v, name)
	if v == nil or type(v) == "string" then return v end
	if meta_of(v) == TEXTURE then return texture_text[v] end
	-- FORMAT: texture( ) part of the wrong kind
	error("texture: " .. name .. " must be a texture link, its hash, base64 texture text or a texture, got " .. I.type_name(v), 3)
end

--[[doc
name: texture( )
kind: reading
group: Players
words: skin cape texture head mannequin base64 link url hash profile
syntax: texture( skin, cape ) → texture   texture{ profile_name = , textures = { skin = { url = , metadata = { model = } }, cape = { url = } } } → texture
lead: A skin, and maybe a cape, as the game takes it: Mojang's "textures" property (base64 text), for the profile field of mannequins and player heads (modify_entity{ entity = m, profile = texture("...") }, a head's profile component). tostring(t) gives the base64 text. Any skin texture also works as a cape. The game loads only textures on textures.minecraft.net: another link, or a texture that doesn't exist there, gives a yellow warning (never an error; the game just shows no skin then). No signature is needed.
arg: skin | text · texture · nil | The skin: the full link ("http://textures.minecraft.net/texture/62ca70..."), the link without http://, "texture/62ca70...", just the hash ("62ca70..."), base64 texture text, or a texture (its skin). nil: no skin (a cape alone).
arg: cape? | text · texture | The cape, in the same forms (a texture or base64 text gives its skin's link: any skin texture works as a cape).
returns: texture
field: textures | table | { skin = { url = text, metadata = { model = "slim" } }, cape = { url = text }, elytra = ... }: the textures in it, each with its link; metadata only where Mojang has it (slim skins). Your own copy.
field: profile_name | text · nil | The player name Mojang wrote in it; nil if none.
field: profile_id | text · nil | The player's UUID Mojang wrote in it (without dashes); nil if none.
field: timestamp | number · nil | When Mojang made it, in milliseconds since 1970; nil if none.
field: signature_required | boolean · nil | Mojang's flag; nil if none.
note: texture{ } takes the same table as the fields above (the keys of Mojang's JSON in small letters with underscores: profileName is profile_name, SKIN is skin); each url takes every short form too.
try: /lullaby run print(tostring(texture("62ca708a5556a89997c17a78ad777ac702e064f2f5a704af9e1ad7d6b9e46582")))
example:
  local look = texture(
      "62ca708a5556a89997c17a78ad777ac702e064f2f5a704af9e1ad7d6b9e46582",
      "texture/9c8fd85fef86945b62908de3b8b4dd05e8ff16191a0a41fda5532f7b16bc63f0"
  )
  modify_entity{
      entity = mannequin,
      profile = look,
  }
expert: Thread | main thread, like every script
expert: Cost | texture( ): 10–50 µs (guess, not measured); each new link is checked once per server run in the background (one request to textures.minecraft.net, at most 100 waiting at a time; more are not checked)
expert: Under the hood | nms/Textures.java: base64 of Mojang's JSON; the check is a HEAD request to https://textures.minecraft.net/texture/<hash>, built from the hash alone
expert: Can fail | a part in no form it knows (not a link, hash or base64 texture); a table that isn't texture{ }'s shape
expert: Reload | textures are plain Lua values: they go with the Lua state
expert: Time limit | checked: it calls into the game, so a script over script_time_limit stops here with the normal red error
status: unconfirmed
]]
function lib.texture(skin, cape)
	local text
	if type(skin) == "table" and meta_of(skin) == nil and cape == nil then
		text = J.texture_from_table(I.wire(skin))
	else
		text = J.texture_make(texture_part(skin, "skin"), texture_part(cape, "cape"))
	end
	local file, line, via = I.script_place(2)
	local now = J.texture_check(text, file, line, via)
	for warning in gmatch(now, "[^\n]+") do I.warn(warning, 2) end
	return I.new_texture(text)
end

local PROFILE = I.value_type("profile", { "name", "uuid", "textures", "textures_signature" }, {})
-- on the wire a profile is vanilla's profile table (Textures.profileIn): name, id and its texture
I.wire_swap[PROFILE] = function(p)
	local t = rawget(p, 3)
	return { name = rawget(p, 1), id = rawget(p, 2), textures = t and texture_text[t] }
end
-- FORMAT: a profile as text
PROFILE.__tostring = function(p) return "profile " .. tostring(rawget(p, 1) or rawget(p, 2)) end

--[[doc
id: profile
name: profile
kind: type
group: Players
words: game profile skin textures head
syntax: profile.name   profile.uuid   profile.textures
lead: A player's profile as the server knows it (name, UUID, skin), from events: event.player_profile in PlayerServerFullCheckEvent, ProfileWhitelistVerifyEvent, ... A value: your own copy, it can't be changed.
field: name | text · nil | The name; nil if the profile has none.
field: uuid | text · nil | The UUID, lowercase with dashes; nil if the profile has none.
field: textures | texture · nil | The skin (and cape) as a texture: the "textures" property (tostring gives the base64 text, as Mojang sends it); nil if none.
field: textures_signature | text · nil | Mojang's signature of textures; nil if unsigned.
expert: Java object | none kept: a plain Lua value; other profile properties than textures aren't shown yet
expert: Stays valid | always (a copy)
expert: Compare | == compares all four fields
expert: Cost | made when the event field is read: 2–10 µs (guess, not measured)
status: unconfirmed
]]
function I.new_profile(name, uuid, textures, signature)
	return setmetatable({ name, uuid, textures and I.new_texture(textures), signature }, PROFILE)
end

local EFFECT = I.value_type("effect", { "id", "amplifier", "duration", "ambient", "show_particles", "show_icon" }, {})
-- FORMAT: an effect as text
EFFECT.__tostring = function(e) return "effect " .. e[1] .. " " .. e[2] end

--[[doc
id: effect
name: effect
kind: type
group: Entities
words: potion status buff debuff mob effect speed poison amplifier level
syntax: effect.id   effect.amplifier   effect.duration   effect.ambient   effect.show_particles   effect.show_icon
lead: A status effect as an entity has it (vanilla's mob effect: speed, poison, ...), from events: event.old_effect and event.new_effect in EntityPotionEffectEvent, event.effect in BeaconEffectEvent. A value: your own copy, it can't be changed.
field: id | text | The effect's id: "minecraft:speed", "minecraft:poison", ...
field: amplifier | number | The level minus 1, as in /effect: 0 is Speed I, 1 is Speed II.
field: duration | number | Seconds left (ticks / 20, so it can be 2.5); math.huge for an infinite effect.
field: ambient | boolean | Whether it comes from a beacon or conduit (fainter particles).
field: show_particles | boolean | Whether it shows particles.
field: show_icon | boolean | Whether it shows its icon in the top right.
example:
  on{ "EntityPotionEffectEvent", function(event)
    if event.new_effect and event.new_effect.id == "minecraft:poison" then event.cancelled = true end
  end }
expert: Java object | none kept: a plain Lua value
expert: Stays valid | always (a copy)
expert: Compare | == compares all six fields
expert: Cost | made when the event field is read: 2–10 µs (guess, not measured)
status: unconfirmed
]]
function I.new_effect(id, amplifier, ticks, ambient, particles, icon)
	return setmetatable({ id, amplifier, ticks < 0 and math.huge or ticks / 20, ambient, particles, icon }, EFFECT)
end

-- A "tree" from Java (Codecs.treeOut: a table of values, e.g. entity.display_data): the marked tables
-- { [true] = kind, ... } become the Lua values they stand for, everything else stays a plain table.
local TREE_VALUES = {
	vec3 = function(t) return I.new_vec3(t[1], t[2], t[3]) end,
	quaternion = function(t) return I.new_quaternion(t[1], t[2], t[3], t[4]) end,
	block_state = function(t) return I.block_state_by_id(t[1]) end,
	color = function(t) return I.new_color(t[1]) end,
	block = function(t) return I.block_at(t[1], t[2], t[3], t[4]) end,
	item_stack = function(t) return I.new_item(t[1]) end,
	text_component = function(t) return I.as_component(t[1]) end,
	entity = function(t) return nested_entity(t[1], t[2]) end,
	effect = function(t) return I.new_effect(t[1], t[2], t[3], t[4], t[5], t[6]) end,
	texture = function(t) return I.new_texture(t[1]) end,
	block_pos = function(t) return I.new_block_pos(t[1], t[2], t[3]) end,
	global_pos = function(t) return lib.global_pos(t[1], I.new_block_pos(t[2], t[3], t[4])) end,
}
local function tree(t)
	for key, value in raw_next, t do
		if type(value) == "table" then
			local kind = rawget(value, true)
			if type(kind) == "string" then t[key] = TREE_VALUES[kind](value) else tree(value) end
		end
	end
	return t
end

-- Java hands a value over as a kind word plus values (ToLua.java; "v" is a plain value, "c" a component, EventBridge
-- adds "v" for enums, keys and UUIDs); this is the one place that turns them into Lua values. Used by event fields,
-- entity fields and java.wrap( ). Nothing (no kind) gives nil.
function I.from_java(kind, a, b, c, d, f, g, h, i)
	if kind == "v" then return a end
	if kind == "tree" then return tree(I.decode(a)) end
	if kind == "player" then return I.player_by_uuid(a) end
	if kind == "entity" then return I.entity_from_java(a, b) end
	if kind == "vec3" then return I.new_vec3(a, b, c) end
	if kind == "location" then return I.new_location(I.world_by_id(a), I.new_vec3(b, c, d), I.new_yaw_pitch(f, g)) end
	if kind == "world" then return I.world_by_id(a) end
	if kind == "block" then return I.block_at(a, b, c, d) end
	if kind == "chunk" then return I.chunk_at(a, b, c) end
	if kind == "block_state" then return I.block_state_by_id(a) end
	if kind == "item_stack" then return I.new_item(a) end
	if kind == "c" then return I.new_component(a, b) end
	if kind == "block_pos" then return I.new_block_pos(a, b, c) end
	if kind == "aabb" then return I.new_aabb(I.new_vec3(a, b, c), I.new_vec3(d, f, g)) end
	if kind == "block_snapshot" then return I.new_block_snapshot(I.block_at(a, b, c, d), I.block_state_by_id(f)) end
	if kind == "profile" then return I.new_profile(a, b, c, d) end
	if kind == "effect" then return I.new_effect(a, b, c, d, f, g) end
	if kind == "played_sound" then return I.new_played_sound(a, b, c, d, f) end
	if kind == "server" then return lib.server end -- a command sent by the console or rcon
	if kind == "damage" then
		return I.new_damage(a, nested_entity(b, c), nested_entity(d, f), g and I.new_vec3(g, h, i) or nil)
	end
	return nil
end

local add_effect_one -- the one-target action, below lib.add_effect (the doc block must sit right above lib.add_effect)
-- entity = e or entities = { ... } (core.lua I.each)
--[[doc
name: add_effect{ }
kind: doing
group: Entities
words: potion effect give buff speed strength poison regeneration invisibility
syntax: add_effect{ entity = entity | player | entities = { ... }, effect = text, amplifier = number, duration = seconds, ambient = boolean, particles = boolean, icon = boolean } → boolean
lead: Gives an entity a potion effect, as /effect give, with every setting vanilla's effects have. A stronger effect of the same kind already there stays (as in vanilla).
arg: entity / entities | entity · player · list of those | Who gets it (entities with health only): one, or a list (exactly one of the two).
arg: effect | text | The effect's id: "speed", "minecraft:poison", ...
arg: amplifier? | number | The level minus 1, as /effect: 0 is Speed I (default), 1 Speed II, up to 255.
arg: duration? | number | Seconds (2.5 works; 20 ticks a second). math.huge: forever. Default 30, as /effect.
arg: ambient? | boolean | true: fainter particles, as from a beacon. Default false.
arg: particles? | boolean | false: no particles. Default true.
arg: icon? | boolean | false: no icon in the top right. Default true.
returns: boolean · number (entity = : false if the entity is gone, has no health, is immune, or has a stronger one; entities = : how many got it)
try: /lullaby run add_effect{ entity = me, effect = "speed", amplifier = 1, duration = 10 }
example: add_effect{
      entity = p,
      effect = "night_vision",
      duration = math.huge,
      particles = false,
      icon = false,
  }
expert: Thread | main thread, like every script
expert: Cost | 5–20 µs (guess, not measured)
expert: Under the hood | vanilla's LivingEntity.addEffect with a MobEffectInstance (Paper's EntityPotionEffectEvent fires, cause PLUGIN)
expert: Can fail | an unknown effect (with close names), a negative duration, an amplifier outside 0 to 255, an unknown field
expert: Reload | effects stay
expert: Time limit | checked: it calls into the game, so a script over script_time_limit stops here with the normal red error
status: unconfirmed
]]
function lib.add_effect(a)
	return I.each(a, "add_effect{}", "entity", "entities", { entity = true, player = true }, add_effect_one, 2)
end
add_effect_one = function(a)
	return J.effect_add(I.wire(entity_action("add_effect", a, "add_effect{ entity = p, effect = \"speed\" }")))
end

local clear_effect_one -- the one-target action, below lib.clear_effect (the doc block must sit right above lib.clear_effect)
-- entity = e or entities = { ... } (core.lua I.each)
--[[doc
name: clear_effect{ }
kind: doing
group: Entities
words: potion effect remove clear milk cure
syntax: clear_effect{ entity = entity | player | entities = { ... }, effect = text } → boolean
lead: Takes a potion effect away, as /effect clear. Without effect every effect goes.
arg: entity / entities | entity · player · list of those | From whom: one, or a list (exactly one of the two).
arg: effect? | text | The effect's id ("poison"); missing: all of them.
returns: boolean · number (entity = : false if there was nothing to take; entities = : how many lost one)
try: /lullaby run clear_effect{ entity = me }
expert: Thread | main thread, like every script
expert: Cost | 3–15 µs (guess, not measured)
expert: Under the hood | vanilla's removeEffect / removeAllEffects (cause PLUGIN)
expert: Can fail | an unknown effect (with close names), an unknown field
expert: Reload | nothing to undo
expert: Time limit | checked: it calls into the game, so a script over script_time_limit stops here with the normal red error
status: unconfirmed
]]
function lib.clear_effect(a)
	return I.each(a, "clear_effect{}", "entity", "entities", { entity = true, player = true }, clear_effect_one, 2)
end
clear_effect_one = function(a)
	return J.effect_clear(I.wire(entity_action("clear_effect", a, "clear_effect{ entity = p, effect = \"poison\" }")))
end

--[[doc
name: clientside_modify_entity{ }
kind: doing
group: Entities
words: fake packet client per-player only glow outline name gamemode creative fly invisible hide show viewer
syntax: clientside_modify_entity{ entity = entity | player | client_entity, player = player | players = { player, ... }, ...fields } → boolean
lead: Changes how an entity looks to some players only: their games are told another value, the server's entity stays as it is. The same field names as modify_entity{ }, for what players' games show. A player can be shown to themselves too: gamemode = "creative" makes their own game act as in creative (and their tab list shows it) while the server still runs survival. Works on client_entity too (only the players given see the change).
arg: entity | entity · player · client_entity | What to change.
arg: player / players | player · list of player | Who sees the change. Exactly one of the two; offline players are skipped.
arg: (fields)? | any | Shown through the entity's data: custom_name, custom_name_visible, glowing, silent, gravity, visible, fire_time (burning or not), freeze_time, air, health, absorption, left_handed, display_data, baby, and every component field (variant, collar, color, profile, ...: another skin for some players). Players: gamemode (their own game and everyone's tab list), flying, can_fly, fly_speed (only when that player is a viewer: their own game), tab_name (the viewers' tab list). Any other field is an error (the games don't get it, or only the server uses it).
returns: boolean (false if the entity is gone)
note: The server sends its own value again whenever it changes on the server: glowing, visible, burning, sneaking and sprinting are one value in vanilla, so a sneak sends the real glowing too; health is sent whenever the entity is hurt. A faked gamemode or flying is only what the player's game believes: the server still checks everything with the real one (creative inventory picks vanish, flying is pulled back). Send it again where needed, for example in an event.
try: /lullaby run clientside_modify_entity{ entity = me, player = me, glowing = true, gamemode = "creative" }
example: -- teammates see each other glow
  for _, a in ipairs(team) do
    clientside_modify_entity{
        entity = a,
        players = team,
        glowing = true,
    }
  end
expert: Thread | main thread, like every script
expert: Cost | 20–100 µs: a copy of the entity is made (a player copy costs more; guess, not measured)
expert: Under the hood | a copy of the entity (a new one of its type, or a player object without a connection, never in a world) takes the entity's current data, modify_entity{ }'s own code changes the copy, and only what changed goes to the viewers as vanilla's entity data packet with the real entity's number; gamemode: vanilla's game event packet and the tab list's update; flying, can_fly, fly_speed: the player's abilities packet; tab_name: the tab list's display name
expert: Can fail | a field it can't show (the error lists the ones it can), nothing to change, a value of the wrong kind, an unknown field
expert: Reload | what the viewers' games were told stays until the server sends the real value
expert: Time limit | checked: it calls into the game, so a script over script_time_limit stops here with the normal red error
status: unconfirmed
]]
function lib.clientside_modify_entity(a)
	local t = entity_action("clientside_modify_entity", a, "clientside_modify_entity{ entity = p, player = me, glowing = true }")
	t.player, t.players = I.receivers(a, "clientside_modify_entity{}")
	return J.client_modify(I.wire(I.entity_values(t)))
end
