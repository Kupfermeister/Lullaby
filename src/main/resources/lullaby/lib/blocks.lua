-- Lullaby library: worlds, blocks, block states, block snapshots and chunks (the places; world folders: worlds.lua).
--
-- Objects are made as entities.lua describes: each exists once, identity in private tables, fields read from Java.
--   world("overworld")                   -> world ("minecraft:overworld") or nil
--   chunk(world, chunk_pos) / location:chunk()  -> chunk (a PLACE: world + chunk_pos)  c.world c.pos c.loaded c.entities
--   block (a PLACE: world + position)    b.state (block_state, nil if the chunk is not loaded)  b.pos  b.world  b.location (its center);  location.block gives one (nil: chunk not loaded)
--   block_state("oak_stairs[facing=north]") / block_state{ id = "oak_stairs", facing = "north" } /
--   block_state{ id = "oak_stairs", properties = { facing = "north" } } (vanilla's codec shape) -> block_state (exists once per state, so == is free)
--                                        s.type (id)  s.<property> (s.facing)  s:with{ facing = "south" }
local J, lib, I = ...

local type, error, setmetatable, tostring, tonumber, raw_next = type, error, setmetatable, tostring, tonumber, next
local gmatch, gsub, match, concat = string.gmatch, string.gsub, string.match, table.concat
local debug_getmetatable = I.debug_getmetatable

local WEAK_KEYS = { __mode = "k" }
local WEAK_VALUES = { __mode = "v" }
local kind_of = I.kind_of
local slot_of = I.slot_of -- object -> its number in Java (Slots.java)

-- The small fields Java reads for worlds, chunks, blocks, block states and the server (nms/WorldFields.java owns the
-- lists; one line each, in that order): name -> number. data.lua uses I.JAVA_FIELDS.world and .server.
local JAVA_FIELDS = {}
do
	local kinds, i = { "world", "chunk", "block", "block_state", "server" }, 0
	for line in gmatch(J.object_fields() .. "\n", "([^\n]*)\n") do
		i = i + 1
		local fields, names = {}, {}
		for name, number in gmatch(line, "([%w_]+)=(%d+)") do
			fields[name] = tonumber(number)
			names[#names + 1] = name
		end
		JAVA_FIELDS[kinds[i]] = { numbers = fields, has = concat(names, ", ") }
	end
end
I.JAVA_FIELDS = JAVA_FIELDS

local function read_only(kind)
	return function(_, key) error(kind .. " fields can't be changed (." .. tostring(key) .. ")", 2) end
end

-- ---------------------------------------------------------------------------------------------------------------
-- Materials and worlds (vanilla ids; "stone" means "minecraft:stone")
-- ---------------------------------------------------------------------------------------------------------------

-- make_slot (optional): Java function that gives an object its slot from its id (worlds; see Slots.java).
local function id_objects(kind, find, make_slot)
	local id_of = setmetatable({}, WEAK_KEYS)
	local by_id = {} -- strong: there are only a few hundred, and the same id must always give the same object
	local meta = {
		__index = function(_, key) I.no_field(kind, key, "no fields yet", 2) end,
		__newindex = read_only(kind),
		__tostring = function(o) return id_of[o] end,
		__metatable = false,
	}
	I.object_meta[kind] = meta
	local function by(id)
		local o = by_id[id]
		if not o then
			o = setmetatable({}, meta)
			id_of[o] = id
			kind_of[o] = kind
			if make_slot then I.give_slot(o, make_slot(id)) end
			by_id[id] = o
		end
		return o
	end
	local function public(x)
		if id_of[x] then return x end
		if type(x) ~= "string" then error(kind .. ": needs an id text like \"stone\", got " .. I.type_name(x), 2) end
		local id = find(x)
		return id and by(id) or nil
	end
	return by, public, id_of
end

local world_id_of
--[[doc
id: world
name: world( )
kind: reading
group: Worlds
words: dimension level overworld nether end save saved data store persist
syntax: world( "overworld" ) → world | nil
lead: A loaded world by its id: "overworld" means "minecraft:overworld". nil if there is none (worlds( ) gives every world, also unloaded ones). Each world exists once, so == works.
arg: id | text · world | The world's id (a world is returned as is).
returns: world · nil
field: id | text | The name every world function takes: "arena_7" ("minecraft:" left out; another namespace stays: "myserver:arena_7"). location.dimension has the full id.
field: loaded | boolean | Whether the world is loaded right now. Worlds from worlds( ) can be unloaded; id and loaded work then too.
field: marks | table · nil | The marks of its register_world{ } (a copy: its template's), a fresh copy each read; nil if it has no register_world{ }. Works for unloaded worlds too.
field: template | world · nil | For a copy made by copy_world{ }: the world it follows (the first one in a chain of copies). nil if it isn't a copy. Works for unloaded worlds too.
field: seed | number · nil | The world's seed. nil while it isn't loaded (so for every field below).
field: min_y | number · nil | The lowest block height (-64 in a normal overworld).
field: max_y | number · nil | The highest block height (319 in a normal overworld).
field: sea_level | number · nil | The height of its seas (63 in a normal overworld).
field: weather | text · nil | "clear", "rain" or "thunder".
field: difficulty | text · nil | "peaceful", "easy", "normal" or "hard" (Paper keeps one per world). modify_world{ } changes it.
field: spawn | location · nil | Where players without a bed or forced spawn appear (vanilla's world spawn: the block's middle, with yaw and pitch). modify_world{ } changes it.
field: gamerules | table · nil | Every gamerule by id (vanilla's without minecraft:) and its value: { keep_inventory = false, random_tick_speed = 3, ... }. A copy. modify_world{ } changes them.
field: players | list of player · nil | The players in it now.
field: entities | list of entity · nil | Every entity in it now, players too, as a new list each read (can be thousands).
field: data | table | Saved data of this world, a table that stays like server.data (it takes the same values, see server). It is saved when this world saves (autosave, /save-all, server stop) and before /lullaby reload, into the world's own folder, so it travels with the world: copy_world{ } copies it, delete_world{ } deletes it. Only while the world is loaded. world.data = { } starts over.
set: data | world.data = { } (a new table; only while loaded)
note: world.data lives in the world's folder as data/lullaby.snbt (world/dimensions/minecraft/<name>/data/lullaby.snbt), readable SNBT you may edit: as with server.data, a change by hand wins and loads at the next /lullaby reload. When the world unloads (unload_world{ }, delete_world{ }, another plugin), its table is emptied and locked: using it is a red error, load the world and read world.data again. unload_world{ save = false } doesn't save it, like the world itself. /lullaby data world <world> [path] shows it.
example:
  local arena = world("arena")
  arena.data.rounds = (arena.data.rounds or 0) + 1
expert: Thread | main thread, like every script
expert: Cost | first time per world 2–10 µs, then 50–200 ns (guess, not measured)
expert: Under the hood | vanilla's dimension id; one object per world, kept
expert: Can fail | x not text or a world; an unknown or unloaded world gives nil
expert: Reload | world objects are made new after reload
expert: Time limit | checked: it calls into the game, so a script over script_time_limit stops here with the normal red error
status: unconfirmed
]]
--[[doc
id: block
name: block
kind: type
group: Blocks
words: place position block object
syntax: block.state   block.parts   block.pos   block.world   block.location
lead: A place in a world: a world plus a block position. Each block exists once, so == works. location.block gives one.
field: state | block_state · nil | The block state there; nil if the chunk is not loaded.
field: parts | table · nil | The entities register_block{ } shows at this block that have a name, by name: block.parts.pen is a block_part, which modify_entity{ } changes. An empty table if none has a name; nil if the chunk is not loaded.
field: pos | block_pos | Its position.
field: world | world | Its world.
field: location | location | A location at the block's center, yaw 0, pitch 0.
field: light | number · nil | The light level there, 0 to 15, as mobs and crops see it: the brighter of sky light (with the time of day and weather) and block light. nil if the chunk is not loaded (so for every field below).
field: sky_light | number · nil | Light from the sky there, 0 to 15 (as if it were noon: the light the block gets from above).
field: block_light | number · nil | Light from blocks (torches, lava, glowstone, ...), 0 to 15.
field: biome | text · nil | The biome's id there, like "minecraft:plains".
field: redstone_power | number · nil | The strongest redstone signal reaching the block from its sides, 0 to 15.
field: chunk | chunk · nil | The chunk it is in.
method: a == b | boolean | The same place.
expert: Java object | none kept: the world id and x, y, z live in Lua; block.state asks Java each time
expert: Stays valid | always (it is a place); block.state is nil while the chunk isn't loaded
expert: Compare | == works: one object per place
expert: Cost | block.state 1–5 µs (a Java call, never cached), block.pos and block.world 0.1–1 µs (guess, not measured)
status: unconfirmed
]]
I.world_by_id, lib.world, world_id_of = id_objects("world", J.world_id, J.world_slot)

-- ---------------------------------------------------------------------------------------------------------------
-- Block states: vanilla keeps every state once and numbers them; Lua keeps one table per number in use.
-- ---------------------------------------------------------------------------------------------------------------

local states = setmetatable({}, WEAK_VALUES)  -- vanilla state number -> block_state (freed when unused)
local state_id = setmetatable({}, WEAK_KEYS)  -- block_state -> its number
local state_info = setmetatable({}, WEAK_KEYS) -- block_state -> { type = id, props = { name -> value }, kinds }
local state_methods = {}

-- Java answers "type" then one line per property: name TAB kind (b = true/false, i = whole number, e = word)
-- TAB value.
local function info_of(s)
	local info = state_info[s]
	if info then return info end
	local text = J.block_state_info(state_id[s])
	local props, kinds = {}, {}
	local type_id
	for line in text:gmatch("[^\n]+") do
		if not type_id then
			type_id = line
		else
			local name, kind, value = line:match("^([^\t]+)\t(.)\t(.*)$")
			kinds[name] = kind
			if kind == "b" then props[name] = value == "true"
			elseif kind == "i" then props[name] = tonumber(value)
			else props[name] = value end
		end
	end
	info = { type = type_id, props = props, kinds = kinds }
	state_info[s] = info
	return info
end

-- A block field of a state (nms/BlockFields.java), read fresh each time (register_block{ } can change it on reload).
-- Java answers lines: name TAB kind TAB value; kinds n (number), b (boolean), t (text; "" is nil), l (list of text),
-- s (sound: break, step, place, hit, fall, volume, pitch). US (\31) separates list entries.
local function field_of(s, key)
	for line in J.block_state_fields(state_id[s]):gmatch("[^\n]+") do
		local name, kind, value = line:match("^([^\t]+)\t(.)\t(.*)$")
		if name == key then
			if kind == "n" then return tonumber(value) end
			if kind == "b" then return value == "true" end
			if kind == "t" then return value ~= "" and value or nil end
			local parts = {}
			for part in (value .. "\31"):gmatch("(.-)\31") do parts[#parts + 1] = part end
			if kind == "l" then
				if value == "" then return {} end
				return parts
			end
			return { ["break"] = parts[1], step = parts[2], place = parts[3], hit = parts[4], fall = parts[5],
				volume = tonumber(parts[6]), pitch = tonumber(parts[7]) }
		end
	end
end

local STATE = {
	__index = function(s, key)
		local info = info_of(s)
		if key == "type" then return info.type end
		if I.BLOCK_FIELD[key] then return field_of(s, key) end
		local value = info.props[key]
		if value ~= nil then return value end
		local n = JAVA_FIELDS.block_state.numbers[key]
		if n then return I.from_java(J.state_get(state_id[s], n)) end
		return state_methods[key]
	end,
	__newindex = function(_, key)
		error("block_state values can't be changed (." .. tostring(key) .. "): use s:with{ ... }", 0)
	end,
	__tostring = function(s)
		local info = info_of(s)
		if not info.text then info.text = J.block_state_text(state_id[s]) end
		return info.text
	end,
	__metatable = false,
}
I.kind_by_meta[STATE] = "block_state"
I.STATE_META = STATE

function I.block_state_by_id(id)
	local s = states[id]
	if not s then
		s = setmetatable({ id }, STATE) -- [1]: the state number, so the wire can send a block_state inside a table
		state_id[s] = id
		states[id] = s
	end
	return s
end

-- block_state("oak_stairs[facing=north]"): vanilla's own text. block_state{ id = "oak_stairs", properties = { facing =
-- "north" } }: vanilla's codec shape (BlockState.CODEC; property values as text). block_state{ id = "oak_slab", type =
-- "top" }: the short form, every key but id is a property as a Lua value (checked like s:with). A table with a
-- properties key is always read as vanilla's codec. Missing properties take their default in every form.
--[[doc
name: block_state( )
kind: reading
group: Blocks
words: block properties stairs
syntax: block_state( "oak_stairs[facing=north]" | { id = text, ... } | { id = text, properties = { } } )
lead: A block state from vanilla's text, from id plus properties, or from vanilla's codec shape. Missing properties take their default.
arg: state | text · table · block_state | The state.
returns: block_state
field: type | text | The block's id, like "minecraft:oak_stairs".
field: <property> | boolean · number · text | Each property by its name: s.facing == "north", s.waterlogged == false, s.age == 3. Can't be changed: use s:with{ }.
field: hardness | number | How long it takes to mine, as vanilla counts it (0: at once, -1: never). Every field register_block{ } sets reads back by the same name: explosion_resistance, friction, speed_factor, jump_factor, light, requires_tool, replaceable, ignited_by_lava, push_reaction, note_instrument, map_color, loot (nil: no drops).
field: sound | table | { break, step, place, hit, fall (sound ids), volume, pitch }.
field: tags | list of text | Its block tags, like "minecraft:mineable/pickaxe".
field: properties | table | Every property and its value: { facing = "north", half = "bottom", waterlogged = false }. An empty table for a block without properties.
field: all_states | list of block_state | Every state this block can be in (an oak_stairs has 80).
field: default | block_state | The block's default state (what /setblock places without [ ]).
field: item | text · nil | The id of the item that places it ("minecraft:oak_stairs"); nil if there is none (fire, water, ...).
field: air · block_entity · random_ticks · solid · occludes · full_block · collision | boolean | What vanilla works out itself: is it air, does it have a block entity (chests, signs, heads), does it tick randomly, is it solid, does it hide faces behind it, is its collision a full cube, does it have collision at all.
method: :with{ property = value, ... } | block_state | The state with these properties changed (vanilla's setValue): s:with{ facing = "south" }. s itself stays as it was.
method: a == b | boolean | The same state (each state exists once).
expert: Thread | main thread, like every script
expert: Cost | from text 5–50 µs, the same state again reuses its object; a property: first time 3–20 µs, then 50–200 ns (guess, not measured)
expert: Under the hood | vanilla's state number (Block.getId) with vanilla's own parser and codec
expert: Can fail | unknown block or property, a value the property can't take (vanilla's message)
expert: Reload | states are made new after reload; the numbers can change on a Minecraft update
expert: Time limit | checked: it calls into the game, so a script over script_time_limit stops here with the normal red error
status: unconfirmed
]]
function lib.block_state(x)
	if state_id[x] then return x end
	if type(x) == "table" and debug_getmetatable(x) == nil then
		if x.properties ~= nil then return I.block_state_by_id(J.block_state_from_table(I.wire(x))) end
		-- FORMAT: block_state table without id
		if type(x.id) ~= "string" then error("block_state{}: needs id = \"oak_stairs\"", 0) end
		local props, any = {}, false
		for key, value in raw_next, x do
			if key ~= "id" then props[key] = value; any = true end
		end
		local s = lib.block_state(x.id)
		if any then s = state_methods.with(s, props) end
		return s
	end
	if type(x) ~= "string" then
		error("block_state needs text like \"oak_stairs[facing=north]\" or a table, got " .. I.type_name(x), 0)
	end
	return I.block_state_by_id(J.block_state_parse(x))
end

local KIND_NAME = { b = "true or false", i = "a whole number", e = "a word" }
-- s:with{ facing = "south" }: the state with these properties changed (vanilla's setValue); s itself never changes.
function state_methods.with(s, changes)
	if not state_id[s] then error("block_state:with needs a block_state (use : not .)", 0) end
	if type(changes) ~= "table" then error("with needs { }: s:with{ facing = \"south\" }", 0) end
	local info = info_of(s)
	local lines, n = {}, 0
	for name, value in pairs(changes) do
		local kind = type(name) == "string" and info.kinds[name]
		if not kind then error(info.type .. " has no property " .. tostring(name), 0) end
		local text
		if kind == "b" and type(value) == "boolean" then text = tostring(value)
		elseif kind == "i" and type(value) == "number" and value == math.floor(value) then text = I.number_text(value)
		elseif kind == "e" and type(value) == "string" then text = value
		else
			error(info.type .. ": " .. name .. " must be " .. KIND_NAME[kind] .. ", got " .. I.type_name(value), 0)
		end
		n = n + 1
		lines[n] = name .. "\t" .. text
	end
	if n == 0 then return s end
	return I.block_state_by_id(J.block_state_with(state_id[s], table.concat(lines, "\n")))
end

-- ---------------------------------------------------------------------------------------------------------------
-- New and changed blocks (register_block{ }); Java does the rest (nms/CustomBlocks.java)
-- ---------------------------------------------------------------------------------------------------------------


local debug_getinfo = debug.getinfo -- private copy: the sandbox removes debug from scripts' reach
-- Java owns the block fields (nms/BlockFields.java): writable names, then (after a tab) read-only ones.
local writable_text, readonly_text = J.block_field_names():match("^(.-)\t(.*)$")
local WRITABLE, BLOCK_FIELD = {}, {}
for name in writable_text:gmatch("[^\n]+") do WRITABLE[#WRITABLE + 1] = name; BLOCK_FIELD[name] = true end
for name in readonly_text:gmatch("[^\n]+") do BLOCK_FIELD[name] = true end
I.BLOCK_FIELD = BLOCK_FIELD -- block_state reads these (STATE above)
local REGISTER_BLOCK_TAKES = I.takes(0, "id", "carrier", "appearance", "particles", "break_sound", "hit_sound", "tags", "entity", unpack(WRITABLE))

-- A block state given as text or block_state -> vanilla's text ("" when not given).
local function state_text(v, key)
	if v == nil then return "" end
	local ok, s = pcall(lib.block_state, v)
	if not ok then error("register_block{}: " .. key .. ": " .. tostring(s), 4) end
	return tostring(s)
end

--[[doc
name: register_block{ }
kind: doing
group: Blocks
words: custom block new block override carrier appearance registry hardness sound loot tool tag all every default group
syntax: register_block{ id = text, carrier = block state, appearance = block state, hardness = number, sound = ..., break_sound = ..., hit_sound = ..., tags = { ... }, entity = blueprint | { ... }, ... }
lead: Declares a new block (an id with its own namespace, like "lullaby:ruby_ore") or changes a vanilla block (an id like "stone"). A new block is a real block on the server: /setblock, events, saving and other plugins see it by its id. It copies all settings and tags of its carrier and is saved in the world as the carrier, so removing Lullaby leaves the carrier. Every field below is vanilla's own setting of the block, really used by the server (hardness in mining, friction when walking, loot when it breaks). Players' games are shown its appearance.
arg: id | text | "namespace:name" for a new block; a vanilla id ("stone") to change that block; "#tag" ("#stairs", "#minecraft:logs") for every block in that block tag; "*" for every block (air excepted). A group takes every field except carrier; its appearance shows every block of the group as that one (["*"] with appearance = "stone": a world of stone), and a block's own register_block{ } appearance wins over it.
arg: carrier? | text · block_state | New blocks only (needed): the vanilla block it copies and is saved as.
arg: appearance? | text · block_state | The vanilla block players see. Default: the carrier (a vanilla block: itself). A vanilla block may take one of its own states: register_block{ id = "red_mushroom_block", appearance = "red_mushroom_block" } shows every mushroom block with all faces, so its other states can be the appearances of new blocks.
arg: hardness? | number | How long it takes to mine, as vanilla counts it (stone 1.5, obsidian 50). 0: breaks at once, -1: never. With custom_hardness on, register_world{ mining_speed = } gets it as m.hardness.
arg: requires_tool? | boolean | Drops only when mined with the right tool (which tools are right: tags).
arg: tags? | list of text | Its block tags, replacing all others, like { "mineable/pickaxe", "needs_iron_tool" }: these decide which tool mines it fast and which is right for drops (as in vanilla), and what else treats it specially.
arg: explosion_resistance? | number | Vanilla's blast resistance (stone 6, obsidian 1200).
arg: friction? | number | Slipperiness (vanilla 0.6, ice 0.98).
arg: speed_factor? | number | Walking speed on it (vanilla 1, soul sand 0.4).
arg: jump_factor? | number | Jump height from it (vanilla 1, honey 0.5).
arg: light? | number | Light it gives, 0 to 15. Light already in the world updates when blocks near it change.
arg: sound? | text · false · table | Its sounds on the server: a block id to take that block's ("stone"), false for none, or { break = , step = , place = , hit = , fall = , volume = , pitch = } (sound ids, also a resource pack's; false: that one silent; missing: stone's). The server plays them where vanilla's server plays block sounds (placing heard by others, steps and falls of mobs and other players). Break and hit sounds in the games don't use it: vanilla sends those as events carrying a block state or only a position, and the game takes the sound from that block (see particles; break_sound and hit_sound change them: hit_sound = "stone" gives stone's hit sound).
arg: particles? | text · block_state · false | The block state put into vanilla's break event and block particle packets: the game shows its particles and plays its break sound. Default: the carrier (a vanilla block: itself). false: those packets and the hit events aren't sent (no break or hit particles and sounds). The hit events (particles and hit sound while mining) carry only a position, so the game takes them from the block it is shown: they can't be changed, only dropped.
arg: break_sound? | boolean · text · table | The sound of breaking it in the games. false: none, the particles stay (vanilla's particles-only break event is sent instead, the one its straw bed uses). A block id ("stone"): that block's break sound, at the volume and pitch the game gives it. A table: that sound instead, with sound{ }'s fields sound, source, volume, pitch and seed (no player, pos or entity: it plays at the block for everyone who sees the break), like { sound = "block.glass.break", pitch = 0.8 }; source missing: "block" (the Blocks volume slider, as vanilla's block sounds). true or missing: vanilla's. The breaker gets it only when the server mines the block (custom_hardness on in the config); with it off, or in creative, the breaker's own game plays its normal break sound.
arg: hit_sound? | boolean · text · table | The sound of hitting it while mining, for everyone, the miner too. false: none, the particles stay (vanilla's particles-only hit event is sent instead). A block id ("stone"): that block's hit sound, at the volume and pitch the game gives it. A table: that sound instead, as for break_sound (vanilla plays the hit sound every 4 ticks, quieter than the break: about volume 0.25 and pitch 0.5 of the block's sound). true or missing: vanilla's. The miner's own game also plays the hit sound of the block it is shown once, when it starts hitting: it does that by itself, so it can't be changed.
arg: loot? | text · false | Its loot table, as the /loot command names them, like "minecraft:blocks/emerald_ore". The table decides everything about the drops (right tool, silk touch, fortune, explosions), as in vanilla. false: drops nothing. Default: vanilla's (a new block: its carrier's).
arg: push_reaction? | text | What pistons do, by vanilla's names: "push_pull" (moved), "push" (pushed only), "popped" (breaks), "immoveable", "ignore_entity".
arg: replaceable? | boolean | Placing a block into it replaces it (like grass or snow).
arg: ignited_by_lava? | boolean | Lava sets it on fire.
arg: note_instrument? | text | The sound of a note block on it ("harp", "bass", "bell", ...).
arg: map_color? | number | Its color on maps: vanilla's map color id, 0 to 63.
arg: entity? | blueprint · list | Entities every player who gets the block sees at it (only in their game, never real entities), shown with the block and gone with it. One blueprint: one entity at the block's center. A list: several, each a blueprint or { blueprint = , offset = vec3(...), name = text } (offset: blocks from the center, x east, y up, z south; name: to change it later with modify_entity{ entity = block.parts.<name>, ... }, different for each entity of the block). Offsets and the entities' turn follow the block: offsets are given as the block faces north (blocks with a facing property; up and down tip them so the north side points that way) or stands at rotation 0 (signs, banners, heads); other blocks keep them as given. A display's own transformation turns with it.
returns: nothing
note: Works only while scripts load (at the top of a file). Minecraft only takes new blocks at server start: a new block (or another carrier) is written into plugins/lullaby/blocks.txt and exists from the next start on (a yellow warning says so); the fields apply at once on every load. A block no script declares anymore stays as it was, so placed ones are kept; delete its line in blocks.txt and restart to remove it. A vanilla block no script changes anymore is vanilla again.
note: Players' games work out mining speed from the block they are shown. With custom_hardness on in the config (true), every game is told it can't mine and the server mines every block as vanilla does, so a block mines at its real speed and a lagging player breaks late, never wrongly. With it off (the default), a block that would mine at another speed is a red error and its fields aren't used. A player's own step, fall and place sounds are made by their own game from the block it shows (vanilla sends them only to the others, so nothing is heard twice).
note: A hardness in one world only (a lobby where nothing breaks) goes into register_world{ blocks = }.
note: Groups ("*", then "#tag" in file order) apply first, then single blocks: a field given for "stone" wins over the same field from "#base_stone_overworld" or "*". A tag means the tag as the data packs give it, before any tags field of Lullaby changes it. With custom_hardness off, blocks of a group that would then mine at another speed than the game thinks get none of the group's fields (one red error says how many). An entity on "*" or a big tag is shown at every such block in every chunk: heavy.
example:
  register_block{
    id = "lullaby:ruby_ore",
    carrier = "stone",
    appearance = "redstone_ore[lit=true]",
    hardness = 3,
    tags = { "mineable/pickaxe", "needs_iron_tool" },
    loot = "minecraft:blocks/diamond_ore",
  }

  -- leaf litter sounds like stone: on the server (steps of others, placing) and when hit or broken
  register_block{
    id = "leaf_litter",
    sound = "stone",
    break_sound = "stone",
    hit_sound = "stone",
  }

  -- every stair takes 4 to mine; oak stairs 1
  register_block{ id = "#stairs", hardness = 4 }
  register_block{ id = "oak_stairs", hardness = 1 }

  -- diamond ore drops emeralds (fortune still works: it is emerald ore's own loot table)
  register_block{ id = "diamond_ore", loot = "minecraft:blocks/emerald_ore" }

  register_block{
    id = "oak_planks",
    break_sound = { sound = "block.glass.break", pitch = 1.5 },
    hit_sound = false,
  }

  -- a pen lying on every crafting table: a yellow body and a black nib
  register_block{
    id = "crafting_table",
    entity = {
      {
        name = "pen",
        blueprint = blueprint{
          type = "block_display",
          display_data = {
            block_state = "yellow_concrete",
            transformation = { translation = vec3(-0.2, 0, -0.03), scale = vec3(0.4, 0.06, 0.06) },
          },
        },
        offset = vec3(0, 0.5, 0.15),
      },
      {
        blueprint = blueprint{
          type = "block_display",
          display_data = {
            block_state = "black_concrete",
            transformation = { translation = vec3(0.2, 0.01, -0.02), scale = vec3(0.06, 0.04, 0.04) },
          },
        },
        offset = vec3(0, 0.5, 0.15),
      },
    },
  }
expert: Thread | main thread, like every script
expert: Cost | declaring: a few µs each, plus up to a few ms per load for checking all tools against changed blocks; players' games: every chunk and block update sent is checked (about 1–5 µs per chunk without changed blocks, guess, not measured)
expert: Under the hood | new blocks are put into vanilla's block registry at plugin load and fields written into vanilla's own block fields (CustomBlocks.java, BlockFields.java); a hook in each player's connection swaps the appearance into every packet that shows a block and rebuilds the effects; server mining in BreakSpeed.java
expert: Can fail | at load: id, carrier, appearance or particles not a block (vanilla's message), a carrier that isn't vanilla, a carrier on a vanilla block, the same id twice, a field of the wrong kind (named), used after loading; an appearance that mines differently with custom_hardness off
expert: Reload | fields, tags, appearances and entities change at once (players get their chunks again); new blocks and carriers at the next server start
expert: Time limit | not checked: it does no work in the game while loading
status: unconfirmed
]]
function lib.register_block(a)
	if type(a) ~= "table" then error("register_block{} needs { }: register_block{ id = \"lullaby:ruby_ore\", carrier = \"stone\" }", 2) end
	if not I.loading then error("register_block{} works only while scripts load (at the top of a file)", 2) end
	I.only(a, "register_block{}", REGISTER_BLOCK_TAKES, 2)
	if type(a.id) ~= "string" then
		error("register_block{}: id must be text like \"lullaby:ruby_ore\", \"stone\", \"#stairs\" or \"*\", got " .. I.type_name(a.id), 2)
	end
	local info = debug_getinfo(2, "Sl")
	I.block_decl(a.id, a, info.source:sub(2), tostring(info.currentline), nil)
end

-- One block declaration to Java (register_block{ } and register_world{ blocks = }, which gives world: that world's
-- own appearance, particles, sounds, entity and hardness). Errors point at the caller's caller (level 3).
function I.block_decl(id, a, file, line, world)
	local fields, any = {}, false
	for key, value in raw_next, a do
		if key ~= "id" and key ~= "carrier" and key ~= "appearance" then fields[key] = value; any = true end
	end
	if world then fields.world = world; any = true end
	if a.particles ~= nil and a.particles ~= false then fields.particles = state_text(a.particles, "particles") end
	if a.entity ~= nil then
		-- Java gets a list of { blueprint = its fields, offset = vec3 or nil, name = text or nil } (Java checks them).
		local list, need = {}, "a blueprint, or a list of blueprints and { blueprint = , offset = vec3(...) }"
		local one = I.blueprint_fields(a.entity)
		-- FORMAT: register_block entity is not a blueprint or list of them
		if one then
			list[1] = { blueprint = I.entity_values(one) }
		elseif type(a.entity) == "table" and debug_getmetatable(a.entity) == nil and #a.entity > 0 then
			for i = 1, #a.entity do
				local e = a.entity[i]
				local bp = I.blueprint_fields(e)
				if bp then
					list[i] = { blueprint = I.entity_values(bp) }
				elseif type(e) == "table" and debug_getmetatable(e) == nil and I.blueprint_fields(e.blueprint) then
					for k in raw_next, e do
						if k ~= "blueprint" and k ~= "offset" and k ~= "name" then
							error("register_block{}: entity[" .. i .. "] takes blueprint, offset and name, got " .. tostring(k), 3)
						end
					end
					list[i] = { blueprint = I.entity_values(I.blueprint_fields(e.blueprint)), offset = e.offset, name = e.name }
				else
					error("register_block{}: entity[" .. i .. "] must be a blueprint or { blueprint = , offset = }, got " .. I.type_name(e), 3)
				end
			end
		else
			error("register_block{}: entity must be " .. need .. ", got " .. I.type_name(a.entity), 3)
		end
		fields.entity = list
	end
	J.block_decl((id:gsub("[\t\n]", " ")), state_text(a.carrier, "carrier"), state_text(a.appearance, "appearance"),
		file, line, any and I.wire(fields) or nil)
end

function I.blocks_begin()
end

-- After all scripts loaded: Java applies the declarations; its problems become normal reports at their lines.
function I.blocks_declared()
	local problems = J.blocks_declare()
	for line in problems:gmatch("[^\n]+") do
		local kind, file, at, message = line:match("^([^\t]*)\t([^\t]*)\t([^\t]*)\t(.*)$")
		J.report(kind, file, tonumber(at) or -1, "register_block{}", message)
	end
end


-- ---------------------------------------------------------------------------------------------------------------
-- Blocks (places)
-- ---------------------------------------------------------------------------------------------------------------

local block_pos = setmetatable({}, WEAK_KEYS) -- block -> { world id, x, y, z }
local blocks = setmetatable({}, WEAK_VALUES)  -- "world|x|y|z" -> block

local BLOCK_META = {
	__index = function(b, key)
		local pos = block_pos[b]
		if key == "state" then
			local id = J.block_state_at(slot_of[I.world_by_id(pos[1])], pos[2], pos[3], pos[4])
			return id and I.block_state_by_id(id) or nil
		end
		if key == "parts" then
			local names = J.block_parts(slot_of[I.world_by_id(pos[1])], pos[2], pos[3], pos[4])
			if names == nil then return nil end
			local list = {}
			for name in gmatch(names, "[^\n]+") do list[name] = I.block_part(b, name) end
			return list
		end
		if key == "pos" then return I.new_block_pos(pos[2], pos[3], pos[4]) end
		if key == "world" then return I.world_by_id(pos[1]) end
		-- the center: tools/docs/design/types.lua takes a block as a location at its center
		if key == "location" then
			return I.new_location(I.world_by_id(pos[1]), I.new_vec3(pos[2] + 0.5, pos[3] + 0.5, pos[4] + 0.5))
		end
		local n = JAVA_FIELDS.block.numbers[key]
		if n then return I.from_java(J.block_get(slot_of[I.world_by_id(pos[1])], pos[2], pos[3], pos[4], n)) end
		I.no_field("block", key, "state, parts, pos, world, location, " .. JAVA_FIELDS.block.has, 2)
	end,
	__newindex = read_only("block"),
	__tostring = function(b) local p = block_pos[b] return "block " .. p[2] .. " " .. p[3] .. " " .. p[4] .. " in " .. p[1] end, -- FORMAT
	__metatable = false,
}
I.object_meta.block = BLOCK_META

--[[doc
name: block_states( )
kind: reading
group: Blocks
words: saved unloaded chunk read save file region disk scan many bulk offline far away
syntax: block_states( world | text, { block_pos | vec3, ... } ) → { block_state | nil, ... }
lead: The block states at many places at once, also in chunks that aren't loaded: those are read from the world's save without loading them, so nothing in the world wakes up. A loaded chunk is read as block.state reads it, and the answer is always the world as it is now (a chunk is saved when it unloads). Waits until every chunk is read, so it works only inside a task (an event handler, a command or run{ }); chunks it already has (loaded, or read recently) answer in the same tick.
arg: 1 | world · text | The world, or its id.
arg: 2 | list of block_pos · vec3 | The places (a vec3 means the block it is in).
returns: list of block_state · nil (in the same order as the places; nil where the chunk was never generated or isn't finished, or the place is above or below the world)
note: Fast when the places are close together: each chunk is read from the disk once (0.2–1 ms, on a background thread, the server doesn't wait), then every block in it costs a few µs. The last chunks read stay in memory (saved_block_cache in config.lua, default 256 chunks, roughly 5–20 MB), so reading the same area again is almost free. Thousands of places in thousands of different chunks every second keep a background thread busy and take a few ticks each time.
example: run{ function()
      local places = {}
      for x = 0, 15 do places[#places + 1] = block_pos(x + 1000, 64, 2000) end
      local states = block_states("overworld", places)
      for i, pos in ipairs(places) do print(pos, states[i]) end
  end }
try: /lullaby run run{ function() print(block_states("overworld", { block_pos(5000, 64, 5000) })[1]) end }
expert: Thread | main thread, like every script; the disk and decoding on background threads
expert: Cost | loaded or remembered chunks 1–5 µs per place; a chunk from the disk 0.2–1 ms of background time, the answer a tick or a few later (guess, not measured)
expert: Under the hood | Paper's region file reader (loadDataAsync, which also sees a save still being written), vanilla's data fixer for chunks from an older Minecraft, vanilla's block codec for each section; nms/SavedBlocks.java
expert: Can fail | world not a loaded world or its id, places not a list of block_pos or vec3, used outside a task
expert: Reload | a read still waiting ends with the reload (the task ends anyway); remembered chunks stay
expert: Time limit | checked at each call into the game; waiting doesn't count
status: unconfirmed
]]
function lib.block_states(w, places)
	if type(w) == "string" then
		local found = lib.world(w)
		-- FORMAT: block_states( ) of a world id that isn't loaded
		if not found then error("block_states: there is no loaded world \"" .. w .. "\"", 2) end
		w = found
	end
	-- FORMAT: block_states( ) arguments of the wrong kind
	if kind_of[w] ~= "world" then error("block_states: the world must be a world or its id, got " .. I.type_name(w), 2) end
	if type(places) ~= "table" or debug_getmetatable(places) ~= nil then
		error("block_states: the places must be a list of block_pos or vec3, got " .. I.type_name(places), 2)
	end
	-- FORMAT: block_states( ) outside a task
	if not I.can_wait() then
		error("block_states( ) waits for the disk, so it only works inside a task (an event handler, a command or run{ })", 2)
	end
	local flat, n = {}, #places
	for i = 1, n do
		local p = places[i]
		local kind = I.type_name(p)
		if kind ~= "block_pos" and kind ~= "vec3" then
			error("block_states: places[" .. i .. "] must be a block_pos or vec3, got " .. kind, 2)
		end
		flat[#flat + 1], flat[#flat + 2], flat[#flat + 3] = p[1], p[2], p[3]
	end
	local r = J.saved_blocks_start(slot_of[w], I.wire(flat))
	if type(r) == "number" then
		local job = r
		r = J.saved_blocks_poll(job)
		while r == nil do
			lib.wait("1t")
			r = J.saved_blocks_poll(job)
		end
	end
	local ids, out = I.decode(r), {}
	for i = 1, n do
		local id = ids[i]
		if id then out[i] = I.block_state_by_id(id) end
	end
	return out
end

-- world: the world's full id; x, y, z: whole numbers in int range (checked by the caller).
function I.block_at(world, x, y, z)
	local key = world .. "|" .. x .. "|" .. y .. "|" .. z
	local b = blocks[key]
	if not b then
		b = setmetatable({}, BLOCK_META)
		block_pos[b] = { world, x, y, z }
		kind_of[b] = "block"
		blocks[key] = b
	end
	return b
end

-- ---------------------------------------------------------------------------------------------------------------
-- Chunks (places: a world plus a chunk_pos, like blocks)
-- ---------------------------------------------------------------------------------------------------------------

local chunk_pos = setmetatable({}, WEAK_KEYS)  -- chunk -> { world id, x, z }
local chunk_objects = setmetatable({}, WEAK_VALUES) -- "world|x|z" -> chunk

-- "p UUID" (a player) or "e UUID SLOT" per line (ToLua.entities) -> a list of objects
local function entity_list(text)
	local list, n = {}, 0
	for kind, uuid, slot in gmatch(text, "(%a) (%S+) ?(%d*)\n") do
		n = n + 1
		list[n] = kind == "p" and I.player_by_uuid(uuid) or I.entity_from_java(uuid, tonumber(slot))
	end
	return list
end

local CHUNK_META = {
	__index = function(c, key)
		local p = chunk_pos[c]
		if key == "world" then return I.world_by_id(p[1]) end
		if key == "pos" then return I.new_chunk_pos(p[2], p[3]) end
		if key == "loaded" then return J.chunk_loaded(slot_of[I.world_by_id(p[1])], p[2], p[3]) end
		if key == "entities" then
			local text = J.chunk_entities(slot_of[I.world_by_id(p[1])], p[2], p[3])
			return text and entity_list(text) or nil
		end
		if key == "data" then return I.chunk_data(c, 2) end -- data.lua
		local n = JAVA_FIELDS.chunk.numbers[key]
		if n then return I.from_java(J.chunk_get(slot_of[I.world_by_id(p[1])], p[2], p[3], n)) end
		I.no_field("chunk", key, "world, pos, loaded, entities, data, " .. JAVA_FIELDS.chunk.has, 2)
	end,
	__newindex = function(c, key, value)
		if key == "data" then return I.set_chunk_data(c, value, 2) end -- data.lua
		-- FORMAT: a chunk field that can't be changed
		error("chunk fields can't be changed (." .. tostring(key) .. "), only c.data", 2)
	end,
	-- FORMAT: a chunk as text
	__tostring = function(c) local p = chunk_pos[c] return "chunk " .. p[2] .. " " .. p[3] .. " in " .. p[1] end,
	__metatable = false,
}
I.object_meta.chunk = CHUNK_META

local MODIFY_CHUNK_TAKES = I.takes(0, "chunk", "force_loaded")

--[[doc
name: modify_chunk{ }
kind: doing
group: Worlds
words: forceload force load keep loaded chunk
sets: chunk
syntax: modify_chunk{ chunk = chunk, force_loaded = true }
lead: Changes a chunk. force_loaded = true keeps it loaded (and loads it now), as /forceload add; false lets it unload again.
arg: chunk | chunk | Which chunk.
arg: force_loaded | boolean | Keep it loaded or not.
returns: boolean (false if its world isn't loaded)
try: /lullaby run modify_chunk{ chunk = me.chunk, force_loaded = true } print(me.chunk.force_loaded)
expert: Thread | main thread, like every script
expert: Cost | 1–10 µs; loading the chunk (true) can take milliseconds (guess, not measured)
expert: Under the hood | vanilla's ServerLevel.setChunkForced, as /forceload; saved with the world
expert: Can fail | not a chunk, force_loaded missing or not true/false
expert: Reload | the chunk stays as it is
expert: Time limit | checked: it calls into the game, so a script over script_time_limit stops here with the normal red error
status: unconfirmed
]]
function lib.modify_chunk(a)
	-- FORMAT: modify_chunk{} without { } or without a chunk
	if type(a) ~= "table" or kind_of[a.chunk] ~= "chunk" then
		error("modify_chunk{}: needs { chunk = chunk, force_loaded = true }", 2)
	end
	I.only(a, "modify_chunk{}", MODIFY_CHUNK_TAKES, 2)
	local p = chunk_pos[a.chunk]
	return J.chunk_modify(I.wire({ chunk = { slot_of[I.world_by_id(p[1])], p[2], p[3] }, force_loaded = a.force_loaded }))
end

-- A chunk's world id, x and z (data.lua keeps c.data by them).
function I.chunk_parts(c)
	local p = chunk_pos[c]
	return p[1], p[2], p[3]
end

-- world: the world's full id; x, z: whole numbers in int range (checked by the caller).
function I.chunk_at(world, x, z)
	local key = world .. "|" .. x .. "|" .. z
	local c = chunk_objects[key]
	if not c then
		c = setmetatable({}, CHUNK_META)
		chunk_pos[c] = { world, x, z }
		kind_of[c] = "chunk"
		chunk_objects[key] = c
	end
	return c
end

--[[doc
name: chunk( )
kind: reading
group: Worlds
words: column area entities loaded save saved data store persist claim
syntax: chunk( world, chunk_pos ) → chunk
lead: A chunk: a 16 × 16 column of a world, full height. It is a place, so it always exists, loaded or not; each chunk exists once, so == works. location:chunk() gives the chunk a location is in. Reading never loads a chunk.
arg: world | world | The world.
arg: pos | chunk_pos | Which chunk: chunk_pos(x, z), in chunks (block x // 16).
returns: chunk
field: world | world | Its world.
field: pos | chunk_pos | Its position, in chunks.
field: loaded | boolean | Whether it is loaded right now.
field: entities | list of entity · nil | Every entity whose position is in this chunk, players too, as a new list each read; nil while the chunk isn't loaded.
field: players | list of player · nil | The players standing in it; nil while it isn't loaded.
field: block_entities | list of block · nil | Every block in it that has a block entity (chests, signs, heads, furnaces, ...); nil while it isn't loaded.
field: force_loaded | boolean | Whether it is kept loaded (as /forceload). Also while unloaded. modify_chunk{ } changes it.
field: inhabited_time | number · nil | Ticks players have spent in it all together (vanilla's InhabitedTime: it makes mobs harder); nil while it isn't loaded.
field: slime_chunk | boolean | Whether slimes spawn in it below y 40 (vanilla's rule from the seed). Also while unloaded.
field: data | table | Saved data of this chunk, a table that stays like server.data (it takes the same values, see server). It is saved inside the chunk itself, so it travels with the chunk: a chunk that is reset or regenerated loses it. Reading it needs the chunk loaded (else a red error: check chunk.loaded). Keep data of single blocks here too, under a key of your own, like chunk.data[x .. "," .. y .. "," .. z]. One text (a value or a key) can be at most 65535 bytes here, the most a chunk holds; a longer one is left out with a red error. chunk.data = { } starts over.
set: data | chunk.data = { } (a new table; only while loaded)
note: A table you keep (local data = chunk.data) stays the chunk's real data, also after the chunk unloads: changes are still saved (at the next autosave Lullaby loads the chunk in the background to write them) and chunk.data gives the same table when the chunk is back. So every chunk's data read since the last /lullaby reload stays in memory and is checked for changes when its world saves. Only if something else changed the chunk's saved data meanwhile (a world editing tool) the chunk's version wins: the old table is then emptied and locked, and using it is a red error. The same happens when the chunk's world unloads. /lullaby data chunk [path] shows the data of the chunk you stand in.
example:
  -- a simple claim
  local chunk = player.location:chunk()
  if chunk.data.owner == nil then chunk.data.owner = player end
expert: Thread | main thread, like every script
expert: Cost | chunk( ): 0.5–2 µs, no Java; chunk.loaded 1–3 µs; chunk.entities 5 µs plus 1–3 µs per entity; chunk.data: the first read in a chunk 10–100 µs (it reads the chunk's saved data), then as any Lua table (guess, not measured)
expert: Under the hood | world + chunk_pos in Lua; loaded: vanilla getChunkNow (never loads); entities: vanilla's entity lookup over the chunk's box, then kept if their chunk position matches; data: one entry "lullaby:data" in the chunk's plugin data (ChunkBukkitValues in the region file), written when the chunk unloads and when its world saves, only when it changed (nms/ChunkData.java)
expert: Can fail | world not a world, pos not a chunk_pos; chunk.data while the chunk isn't loaded
expert: Reload | chunk objects are made new after reload; chunk.data is written into the chunks before and read again after
expert: Time limit | not checked by chunk( ) (plain Lua); checked by chunk.loaded, chunk.entities and the first chunk.data in a chunk (they call into the game)
status: unconfirmed
]]
function lib.chunk(world, pos)
	-- FORMAT: chunk( ) with wrong arguments
	if kind_of[world] ~= "world" then error("chunk: world must be a world, got " .. I.type_name(world), 2) end
	if I.type_name(pos) ~= "chunk_pos" then error("chunk: pos must be a chunk_pos, got " .. I.type_name(pos), 2) end
	return I.chunk_at(tostring(world), pos[1], pos[2])
end

-- A block snapshot: a value whose state can be changed (only inside an event, where the change goes back: events.lua).
local SNAPSHOT = I.value_type("block_snapshot", { "block", "state" }, {})
-- FORMAT: a block_snapshot as text
SNAPSHOT.__tostring = function(s) return "block_snapshot " .. tostring(rawget(s, 2)) .. " at " .. tostring(rawget(s, 1)) end
local STATE_META = I.STATE_META

--[[doc
id: block_snapshot
name: block_snapshot
kind: type
group: Blocks
words: snapshot blockstate new state grow form spread tree structure
syntax: snapshot.block   snapshot.state   snapshot.state = block_state
lead: A block and the state it has, would get or had, from events: event.new_state in BlockFormEvent, BlockGrowEvent, ..., event.blocks in StructureGrowEvent (a list of them). Changing snapshot.state inside on{ } changes what the event places, where the event's page says the field can be changed; anywhere else a change is a red error when the handler ends (never silently lost).
field: block | block | Where.
field: state | block_state | The state. The only field that can be changed.
set: state | snapshot.state = block_state
example:
  -- trees grow birch logs instead of oak logs
  on{ "StructureGrowEvent", function(event)
    for _, snapshot in ipairs(event.blocks) do
      if snapshot.state.type == "minecraft:oak_log" then snapshot.state = block_state("birch_log") end
    end
  end }
expert: Java object | none kept: a Lua value (block and block_state); in an event, the change is written back into Paper's BlockState when the handler ends or first waits
expert: Stays valid | always (a copy)
expert: Compare | == compares block and state
expert: Cost | made when the event field is read: 2–10 µs per snapshot (guess, not measured)
status: unconfirmed
]]
function I.new_block_snapshot(block, state)
	return setmetatable({ block, state }, SNAPSHOT)
end
-- s.state = x: the fields live in [1], [2], so the name reaches __newindex; checked here (Java can't see an object's
-- kind), then stored in [2], where events.lua looks for a change.
SNAPSHOT.__newindex = function(s, key, value)
	-- FORMAT: a block_snapshot field that can't be changed, or state of the wrong kind
	if key ~= "state" then error("block_snapshot: only state can be changed (." .. tostring(key) .. ")", 2) end
	if I.debug_getmetatable(value) ~= STATE_META then
		error("block_snapshot: state must be a block_state, got " .. I.type_name(value), 2)
	end
	rawset(s, 2, value)
end


-- ---------------------------------------------------------------------------------------------------------------
-- Block parts: the named entities register_block{ } shows at a block (nms/BlockParts.java). modify_entity{ } takes
-- them (entities.lua sends a block_part here); a part has no slot of its own, like a block.
-- ---------------------------------------------------------------------------------------------------------------

local part_of = setmetatable({}, WEAK_KEYS)      -- block_part -> { block, name }
local part_objects = setmetatable({}, WEAK_VALUES) -- "world|x|y|z|name" -> block_part

--[[doc
id: block_part
name: block_part
kind: type
group: Blocks
words: part entity display block pen register_block entity name change animate
syntax: part.block   part.name
lead: One named entity that register_block{ } shows at one block, from block.parts (block.parts.pen). modify_entity{ } changes it in the games that show that block right now: the same fields as on a client_entity (display_data, glowing, custom_name, ...), plus reset = true, which puts it back to how register_block{ } shows it (give no other fields then).
field: block | block | The block it belongs to.
field: name | text | Its name from register_block{ }'s entity list.
note: A change is for animations: it lives only in the games that show the block when it is made, like the entity itself, and is never saved. A player who joins, comes back into range, rejoins or gets the chunk again sees the part as register_block{ } gives it; so does everyone after the block changes to another block or the server restarts. Changes one after the other build on each other in each game (glowing, then a scale: both). A display's interpolation animates the change as in vanilla (give display_data's interpolation). modify_entity{ } gives back false if the chunk isn't loaded or the block there has no entity of that name.
example:
  -- the pen on a crafting table glows for everyone who sees it when someone right-clicks the table
  on{ "PlayerInteractEvent", function(event)
    local block = event.clicked_block
    if event.action == "right_click_block" and block.state.type == "minecraft:crafting_table" then
      modify_entity{
        entity = block.parts.pen,
        glowing = true,
      }
    end
  end }
expert: Java object | none kept: the block and the name live in Lua; modify_entity{ } finds the entity each time
expert: Stays valid | always (it is a place and a name); changing it does nothing and gives false while the block there has no entity of that name
expert: Compare | == works: one object per block and name
expert: Cost | modify_entity{ } on it 20–100 µs plus one packet per player who sees the block (guess, not measured)
expert: Under the hood | BlockParts.java: the entity's data made as modify_entity{ } would make it, sent as vanilla's entity data packet to each game showing the block; each player's hook remembers it only while that game shows the entity
expert: Reload | changes stay in the games until they show the block anew
status: unconfirmed
]]
local BLOCK_PART_META = {
	__index = function(p, key)
		local d = part_of[p]
		if key == "block" then return d[1] end
		if key == "name" then return d[2] end
		I.no_field("block_part", key, "block, name", 2)
	end,
	__newindex = read_only("block_part"),
	__tostring = function(p) local d = part_of[p] return "block_part " .. d[2] .. " of " .. tostring(d[1]) end, -- FORMAT
	__metatable = false,
}
I.object_meta.block_part = BLOCK_PART_META

function I.block_part(block, name)
	local pos = block_pos[block]
	local key = pos[1] .. "|" .. pos[2] .. "|" .. pos[3] .. "|" .. pos[4] .. "|" .. name
	local p = part_objects[key]
	if not p then
		p = setmetatable({}, BLOCK_PART_META)
		part_of[p] = { block, name }
		kind_of[p] = "block_part"
		part_objects[key] = p
	end
	return p
end

-- modify_entity{ entity = a block_part, ... }: every field but entity (and target, which a part ignores like a
-- client_entity) goes to Java, which checks them as modify_entity{ } does.
function I.block_part_modify(a)
	local d = part_of[a.entity]
	local pos = block_pos[d[1]]
	local fields = {}
	for key, value in raw_next, a do
		if key ~= "entity" and key ~= "target" then fields[key] = value end
	end
	return J.block_part_modify(slot_of[I.world_by_id(pos[1])], pos[2], pos[3], pos[4], d[2], I.wire(I.entity_values(fields)))
end

local MODIFY_BLOCK_TAKES = I.takes(0, "block", "state", "physics")

--[[doc
name: modify_block{ }
kind: doing
group: Blocks
words: set place change replace setblock block state put physics update keep turn
syntax: modify_block{ block = block, state = block_state | text | { id = text, property = value, ... }, physics = boolean } → boolean
lead: Puts a block at a place, as /setblock does: every player sees it at once, the old block's contents (a chest's items) are gone, no event fires and nothing drops.
arg: block | block | Where, like event.block or location.block.
arg: state | block_state · text · table | Text or a block_state replaces the whole block: "oak_slab" is a bottom oak slab whatever stood there (missing properties take their default), "oak_stairs[facing=east]" an east stair. A table changes only what it names and keeps the rest of the block there: { facing = "east" } turns it; { id = "stone_stairs" } makes an oak stair a stone stair facing the same way (every property the new block also has, with a value it takes, is kept; the others take their default); { id = "stone_stairs", half = "top" } both. A new block of register_block{ } by its id.
arg: physics? | boolean | true: like plain /setblock: the block fits itself to its neighbors (stairs connect, fences join; properties you named stay as given) and the neighbors react (water flows in, sand falls, redstone updates, a torch with nothing to hold on to pops off). false or missing: like /setblock ... strict: it is placed exactly as given and nothing around reacts until something else updates it.
returns: boolean (false: the chunk isn't loaded, so nothing changed)
try: /lullaby run modify_block{ block = me.location.block, state = "gold_block" }
example:
  -- a gold block where a player right-clicks
  on{ "PlayerInteractEvent", function(event)
    if event.action == "right_click_block" then
      modify_block{
        block = event.clicked_block,
        state = "gold_block",
      }
    end
  end }

  -- every oak stair a player clicks becomes a stone stair, turned the same way
  on{ "PlayerInteractEvent", function(event)
    local block = event.clicked_block
    if event.action == "right_click_block" and block.state.type == "minecraft:oak_stairs" then
      modify_block{
        block = block,
        state = { id = "stone_stairs" },
        physics = true,
      }
    end
  end }
expert: Thread | main thread, like every script
expert: Cost | 5–50 µs plus, with physics, the neighbors' updates, and one packet per player who sees the block (guess, not measured)
expert: Under the hood | as vanilla's SetBlockCommand: ServerLevel.setBlock with UPDATE_CLIENTS and UPDATE_SKIP_ALL_SIDEEFFECTS (physics false, like strict); physics true: Block.updateFromNeighbourShapes, the named properties put back, setBlock with UPDATE_CLIENTS and UPDATE_SKIP_BLOCK_ENTITY_SIDEEFFECTS, then updateNeighboursOnBlockSet. The table form reads the state there first (Nms.blockStateCarry keeps the properties by name)
expert: Can fail | block not a block, state not a block state or a property the block hasn't (vanilla's message), physics not true or false, an unknown field
expert: Reload | changes stay (it is the world)
expert: Time limit | checked: it calls into the game, so a script over script_time_limit stops here with the normal red error
status: unconfirmed
]]
function lib.modify_block(a)
	-- FORMAT: modify_block{} without { }, block, state or physics
	if type(a) ~= "table" then error("modify_block{} needs { }: modify_block{ block = b, state = \"stone\" }", 2) end
	I.only(a, "modify_block{}", MODIFY_BLOCK_TAKES, 2)
	if kind_of[a.block] ~= "block" then error("modify_block{}: block must be a block, got " .. I.type_name(a.block), 2) end
	if a.physics ~= nil and type(a.physics) ~= "boolean" then
		error("modify_block{}: physics must be true or false, got " .. I.type_name(a.physics), 2)
	end
	local pos = block_pos[a.block]
	local slot = slot_of[I.world_by_id(pos[1])]
	local state, named = a.state, "*" -- named: the properties the script gave, kept as given with physics
	if type(state) == "string" then
		local ok, s = pcall(lib.block_state, state)
		if not ok then error("modify_block{}: state: " .. tostring(s), 2) end
		named = (gsub(gsub(match(state, "%[(.*)%]") or "", "=[^,]*", ""), ",", "\n"))
		state = s
	elseif type(state) == "table" and debug_getmetatable(state) == nil then
		-- the table form: the state there, with only what the table names changed
		local now = J.block_state_at(slot, pos[2], pos[3], pos[4])
		if not now then return false end
		if state.id ~= nil and type(state.id) ~= "string" then
			error("modify_block{}: state.id must be a block id like \"stone_stairs\", got " .. I.type_name(state.id), 2)
		end
		local base = now
		if state.id ~= nil then
			local ok, s = pcall(lib.block_state, state.id)
			if not ok then error("modify_block{}: state: " .. tostring(s), 2) end
			base = J.block_state_carry(now, state_id[s])
		end
		local props, names, any = {}, {}, false
		for key, value in raw_next, state do
			if key ~= "id" then props[key] = value; names[#names + 1] = tostring(key); any = true end
		end
		local s = I.block_state_by_id(base)
		if any then
			local ok, r = pcall(state_methods.with, s, props)
			if not ok then error("modify_block{}: state: " .. tostring(r), 2) end
			s = r
		end
		state, named = s, concat(names, "\n")
	end
	if not state_id[state] then
		error("modify_block{}: state must be a block_state, text like \"stone\" or a table like { facing = \"east\" }, got " .. I.type_name(state), 2)
	end
	return J.block_set(slot, pos[2], pos[3], pos[4], state_id[state], a.physics == true, named)
end
