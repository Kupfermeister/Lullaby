-- Lullaby library: worlds as folders on disk (Java side: nms/Worlds.java).
--
--   worlds()                                        -> { world, ... } every world, loaded or not (world.loaded)
--   create_world{ "arena", generator, biome, layers, seed, structures }   makes and loads a new world -> world
--   load_world{ "arena" }                           -> world (already loaded: the same world)
--   unload_world{ "arena", move_to, save }          players in it go to move_to (default: the main world's spawn)
--   register_world{ "arena", ... }                  while loading: a world's generator, rules, group, marks, entering
--   copy_world{ "from", "to", regions, seed }       waits until the copy is done (a worker thread copies)
--   delete_world{ "arena", move_to }                unloads it first if loaded; kept in temp until the next start
--   modify_world{ "arena", difficulty, spawn, gamerules }
-- The world always goes first, without a field name (copy_world{ }: from, then to). Names are ids like world( ) takes
-- and world.id gives: "arena_7" means "minecraft:arena_7"; a world object works too. Every value is checked in Java;
-- Lua only turns world objects into their id and location objects into numbers.
local J, lib, I = ...

local type, error, tostring = type, error, tostring
local gmatch = string.gmatch
local kind_of, slot_of = I.kind_of, I.slot_of

-- move_to -> world slot, x, y, z, yaw, pitch (slot 0: none given).
local function place(l, what)
	if l == nil then return 0, 0, 0, 0, 0, 0 end
	-- FORMAT: move_to of the wrong kind
	if I.type_name(l) ~= "location" then error(what .. ": move_to must be a location, got " .. I.type_name(l), 3) end
	local pos, rot = l[2], l[3]
	return slot_of[l[1]], pos[1], pos[2], pos[3], rot[1], rot[2]
end

local function needs_table(a, what, example)
	-- FORMAT: a world function called without { }
	if type(a) ~= "table" then error(what .. " needs { }: " .. example, 3) end
end

-- The world a world function names: a[i] (the first value; copy_world{ }'s to is the second). The old field name
-- (id =, world =, from =, to =, before 0.1.38) is an error that shows the new way, so an old script doesn't quietly
-- name no world. Missing is an error too. Gives the name as text; errors at the script's line (level 3).
local ORDINAL = { "first", "second" }
local function world_at(a, i, what, old, example)
	-- FORMAT: a world function given the world by its old field name
	if a[old] ~= nil then error(what .. ": the world goes " .. ORDINAL[i] .. ", without " .. old .. " =: " .. example, 3) end
	local v = a[i]
	-- FORMAT: a world function without its world
	if v == nil then error(what .. ": the world is missing (it goes " .. ORDINAL[i] .. "): " .. example, 3) end
	if type(v) == "string" then return v end
	if kind_of[v] == "world" then return tostring(v) end
	-- FORMAT: a world value that is neither a name nor a world
	error(what .. ": the " .. ORDINAL[i] .. " value must be a world name or a world, got " .. I.type_name(v), 3)
end

--[[doc
name: worlds( )
kind: reading
group: Worlds
words: list folders maps arenas levels dimensions saved
syntax: worlds( ) → { world, ... }
lead: Every world the server has, as world objects: the loaded ones and every world folder on disk, sorted by id. world.loaded says whether one is loaded, world.id is the name every world function takes ("arena_7"). Each world exists once, so a world from here == world( "arena_7" ) once it is loaded.
returns: list of world
example:
  -- load a world, make it first if it doesn't exist
  local exists = false
  for _, w in ipairs(worlds()) do
    if w.id == "arena_map" then exists = true end
  end
  if not exists then create_world{ "arena_map", generator = "void" } end
  load_world{ "arena_map" }
expert: Thread | main thread, like every script
expert: Cost | reads the world folders on disk: 0.1–2 ms (guess, not measured); don't call it every tick
expert: Under the hood | the folders in world/dimensions/<namespace>/ that have a data or region folder, plus every loaded world (nms/Worlds.java)
expert: Can fail | the world folders can't be read
expert: Reload | nothing to undo
expert: Time limit | checked: it calls into the game, so a script over script_time_limit stops here with the normal red error
status: unconfirmed
]]
function lib.worlds()
	local out = {}
	for id in gmatch(J.world_list(), "([^\t\n]+)\t[01]\n") do
		out[#out + 1] = I.world_by_id(id) -- also for unloaded worlds: world.loaded reads it live
	end
	return out
end

--[[doc
name: create_world{ }
kind: doing
group: Worlds
words: new world make generate void empty flat superflat arena map biome seed dimension
syntax: create_world{ text, generator = text, biome = text, layers = { { block = text, height = number }, ... }, seed = number | text, structures = boolean } → world
lead: Makes a new world and loads it. Its generator is saved in the world, so it stays the same after load_world{ } and in every copy.
arg: 1 | text | The new world's name: a-z, 0-9, _, - and . ("arena_7", or "myserver:arena_7" for another namespace). Its folder is world/dimensions/minecraft/arena_7.
arg: generator? | text | "void" (nothing at all), "flat", "normal" (the default), "large_biomes" or "amplified".
arg: biome? | text | Only for "void" and "flat": the biome everywhere ("cherry_grove"); it sets sky, fog, water and grass color, weather, particles and music. Default "the_void" for void, "plains" for flat. A wrong name is an error that suggests close ones.
arg: layers? | list of table | Only for "flat": the layers from the bottom up, each { block = "stone", height = 3 }. Default: bedrock, two dirt, grass block.
arg: seed? | number · text | The seed; text works as in the create world screen. Default random.
arg: structures? | boolean | Villages, trial chambers and so on. Default false for void and flat, true for the others.
returns: world
try: /lullaby run create_world{ "try_flat", generator = "flat", biome = "cherry_grove" }
note: The server stands still while the world is made: a void or flat world is quick, normal terrain takes longer. For arenas, build one map and copy it with copy_world{ }. A void world's spawn is 0, 64, 0 in the air. The world is not loaded again by itself after a restart: call load_world{ } when your script starts.
example:
  create_world{ "arena", generator = "void", biome = "cherry_grove" }
  create_world{ "snow", generator = "flat", biome = "snowy_plains",
    layers = { { block = "bedrock", height = 1 }, { block = "snow_block", height = 3 } } }
expert: Thread | main thread, like every script
expert: Cost | the server stands still while Paper makes the world: void or flat 0.1–1 s, normal terrain several seconds (guess, not measured)
expert: Under the hood | Paper's WorldCreator; void and flat as vanilla's flat world settings (JSON, the same as server.properties' generator-settings), with decorations off
expert: Can fail | an unknown field (the error lists the ones it takes), a bad name, a name that is taken, an unknown generator, biome or block, biome or layers with a generator that doesn't take them, layers higher than the world, the name is being copied right now
expert: Reload | the world stays loaded
expert: Time limit | checked: it calls into the game, so a script over script_time_limit stops here with the normal red error
status: unconfirmed
]]
function lib.create_world(a)
	local example = 'create_world{ "arena", generator = "void" }'
	needs_table(a, "create_world{}", example)
	local t = {}
	for k, v in next, a do t[k] = v end
	-- Java reads the name as id (Worlds.java); a[1] must be text (a new world has no world object yet)
	t.id, t[1] = world_at(a, 1, "create_world{}", "id", example), nil
	return I.world_by_id(J.world_create(I.wire(t)))
end

-- ---------------------------------------------------------------------------------------------------------------
-- register_world{ } (Java side: nms/WorldRules.java). Java keeps the generator, gamerules, game mode, inventory group
-- and forced spawn; Lua keeps marks and the entering and leaving functions. Copies follow their template's.
-- ---------------------------------------------------------------------------------------------------------------

local debug_getinfo = debug.getinfo -- private copy: the sandbox removes debug from scripts' reach
local meta_of = I.debug_getmetatable
local REGISTER_TAKES = I.takes(1, "generator", "dimension", "biome", "layers", "seed", "structures", "load",
	"game_mode", "inventory", "gamerules", "forced_spawn", "marks", "blocks", "entering", "leaving", "mining_speed",
	"entities")
local declared = {}   -- this load: what Java gets, one table per register_world{ }
local own = {}        -- this load: full id -> { marks = , entering = , leaving = , mining_speed = , entities = }
local registered = {} -- after loading: the same (the load's own table, swapped in whole)

-- A plain table copied deep; values (vec3, item_stack, ...) and functions stay as they are.
local function deep_copy(t)
	local out = {}
	for k, v in next, t do
		if type(v) == "table" and meta_of(v) == nil then v = deep_copy(v) end
		out[k] = v
	end
	return out
end

-- forced_spawn (and an entities entry's location; field: its name in errors): false/nil -> false; a vec3, a location
-- or { pos = vec3, rot = yaw_pitch } -> { x, y, z, yaw, pitch }.
local function spawn_of(v, field)
	field = field or "forced_spawn"
	if v == nil or v == false then return false end
	local kind = I.type_name(v)
	if kind == "vec3" then return { v[1], v[2], v[3], 0, 0 } end
	if kind == "location" then
		local pos, rot = v[2], v[3]
		return { pos[1], pos[2], pos[3], rot[1], rot[2] }
	end
	if type(v) == "table" and meta_of(v) == nil and I.type_name(v.pos) == "vec3" then
		local rot = v.rot
		-- FORMAT: forced_spawn rot of the wrong kind
		if rot ~= nil and I.type_name(rot) ~= "yaw_pitch" then
			error("register_world{}: " .. field .. ".rot must be a yaw_pitch, got " .. I.type_name(rot), 3)
		end
		return { v.pos[1], v.pos[2], v.pos[3], rot and rot[1] or 0, rot and rot[2] or 0 }
	end
	-- FORMAT: forced_spawn of the wrong kind
	error("register_world{}: " .. field .. " must be false, a vec3, a location or { pos = vec3, rot = yaw_pitch }, got "
		.. I.type_name(v), 3)
end

--[[doc
name: register_world{ }
kind: doing
group: Worlds
words: world settings rules arena lobby minigame gamerule game mode gamemode adventure creative inventory group kit separate spawn forced dimension datapack generator template instance marks points entering leaving join enter entities placed npc hologram always respawn fixed spawn
syntax: register_world{ text | world, generator = text, dimension = text, seed = number | text, load = boolean, game_mode = text, inventory = text, gamerules = { ... }, forced_spawn = false | vec3 | location, marks = { ... }, blocks = { ... }, entities = { ... }, entering = function, leaving = function, mining_speed = function, ... }
lead: Declares a world and how it works: it is made if it doesn't exist, loaded (unless load = false) and gets its settings at every load of the scripts. Players get the world's game mode and the inventory of its group whenever they get into it. The world goes first, without a field name; every other field is optional.
arg: 1 | text · world | The world's name ("arena", "minecraft:overworld"). The main world works too, for everything except the generator fields.
arg: generator? | text | "void", "flat", "normal", "large_biomes", "amplified" or "dimension" (the generator of the dimension below, for example a datapack's own terrain). Used for new terrain: chunks made before stay as they are. Default for a new world: "normal"; an existing world keeps its own unless you give one.
arg: dimension? | text | The dimension the world is like: sky, light, height, beds, ceiling. "overworld" (the default for a new world), "the_nether", "the_end", or a datapack's ("mypack:skylands", from data/mypack/dimension/skylands.json). With generator = "dimension" its terrain too.
arg: biome? | text | Only with generator "void" or "flat": the biome everywhere. With another generator it is ignored (yellow warning).
arg: layers? | list of table | Only with generator "flat": the layers from the bottom up, as in create_world{ }. With another generator they are ignored (yellow warning).
arg: seed? | number · text | The seed for new terrain. Default for a new world: random; an existing world keeps its own.
arg: structures? | boolean | Villages, trial chambers and so on, in new terrain.
arg: load? | boolean | Default true: loaded at every start and reload. false for templates you only copy (copy_world{ } needs them unloaded).
arg: game_mode? | text | "survival" (the default), "creative", "adventure" or "spectator": set whenever a player gets into the world (teleport, portal, respawn, join).
arg: inventory? | text | The inventory group, default "default". Worlds with the same group share the players' inventory; getting into a world of another group swaps it: inventory, armor, offhand, ender chest, xp, health, food, effects and the respawn point (a bed set in an arena belongs to the arena's group).
arg: gamerules? | table | Gamerules by the game's own names, { keep_inventory = true, fall_damage = false }, set at every load. Those you don't list stay as the world has them. An unknown name is an error that suggests close ones.
arg: forced_spawn? | false · vec3 · location · table | Where players arrive when they join, respawn without a bed, come through a portal or are sent with teleport{ world = } (an exact teleport{ location = } still goes where it says). A vec3, a location (its world is not used) or { pos = vec3, rot = yaw_pitch }. false (the default): they come back to where they last were in this world, else the world's spawn.
arg: marks? | table | Your own fixed values for this world: places, numbers, anything ({ red_base = vec3(40, 64, 0), rounds = 3 }). Read with world.marks.red_base.
arg: blocks? | table | register_block{ } over the blocks of this world only, keys as register_block{ } takes them ("stone", "#logs", "*"): { ["*"] = { hardness = -1 } } (a lobby where nothing breaks), { stone = { appearance = "red_wool" } }. Takes appearance, particles, break_sound, hit_sound, entity and hardness (needs custom_hardness = true in the config); a field you don't give stays as register_block{ } (or vanilla) has it. Other fields (sound, friction, loot, tags, carrier, ...) are one value for the whole server, kept in the game's block itself, so they can only be set with register_block{ }. With custom_hardness off, an appearance that mines differently is an error, as in register_block{ }.
arg: entities? | table | Entities that belong to this world, by a name you pick: { spawn_pig = { blueprint = b, location = vec3(0.5, 64, 0.5), spawned = function(event) ... end } }. Each takes blueprint = b or type = "pig", a location (a vec3, a location whose world is not used, or { pos = vec3, rot = yaw_pitch }), any field of blueprint{ }, and spawned (optional). Each one is made once at every start, /lullaby reload and load of the world, as soon as its chunk is loaded (it never loads the chunk), with summon{ }, and then spawned runs as its own task with event.entity, event.world and event.name. From then on it is a normal entity: it is saved, stays when its chunk unloads, can walk away, be changed and die (a dead one stays dead until the next start, reload or world load). At the next one, the old one is removed wherever it is (one in a chunk that isn't loaded: when that chunk loads) and a new one is made at its location. For holograms and NPCs, change them with clientside_modify_entity{ } in spawned.
arg: entering? | function | Runs as its own task when a player gets into the world, with event.player, event.world, event.from (the world they came from, nil at join) and event.cause ("teleport", "portal", "respawn", "join", "first_join"). It runs after the inventory swap and the game mode.
arg: leaving? | function | Runs when a player goes into another world, with event.player, event.world (the one being left), event.to and event.cause. It runs before the inventory swap.
arg: mining_speed? | function | How fast players mine in this world (needs custom_hardness = true in the config). Runs every tick for each player mining a block, with m.player, m.block, m.state, m.hardness, m.tool_speed, m.correct_tool_for_drops, m.mining_efficiency, m.haste, m.mining_fatigue, m.block_break_speed, m.submerged_mining_speed, m.eyes_in_water and m.on_ground, and gives the share of the block broken per tick (it breaks at 1; 0 never, math.huge at once). Default: vanilla's formula, written out on the guide page Mining speed to copy and change. It can't wait; an error or a result that isn't a number of 0 or more is a red error and that block doesn't break.
returns: nothing
note: Only while scripts load (at the top of a file), like register_block{ }. Copies made by copy_world{ } follow the registration of the world they were copied from (gamerules, game mode, group, forced spawn, marks, blocks, entities (each copy gets its own), entering, leaving and mining_speed), so one register_world{ } covers arena_1 to arena_50. Unregistered worlds are in group "default" and keep vanilla's game mode, so register the main world too if players come back from an adventure-mode arena. A generator, dimension or seed change on a world that is loaded right now takes effect the next time it loads (the main world's comes from server.properties). Removing a register_world{ } keeps the world and its files; it just has no rules any more.
example:
  register_world{
    "arena",
    generator = "void",
    biome = "cherry_grove",
    load = false,
    game_mode = "adventure",
    inventory = "arena",
    gamerules = {
      keep_inventory = true,
      fall_damage = false,
    },
    forced_spawn = vec3(0.5, 64, 0.5),
    marks = {
      red_base = vec3(40, 64, 0),
      blue_base = vec3(-40, 64, 0),
    },
    entering = function(event)
      message{
        player = event.player,
        text = "Welcome to " .. event.world.id,
      }
    end,
  }

  register_world{
    "overworld",
    game_mode = "survival",
    entities = {
      spawn_pig = {
        type = "pig",
        location = vec3(0.5, 64, 3.5),
        custom_name = "Wilbur",
        spawned = function(event)
          modify_entity{
            entity = event.entity,
            glowing = true,
          }
        end,
      },
    },
  }
expert: Thread | main thread, like every script
expert: Cost | at load: each world to make or load stands the server still for 0.05–1 s, a normal-terrain world several seconds; a swap of inventory groups 0.1–1 ms per player (guess, not measured)
expert: Under the hood | nms/WorldRules.java writes vanilla's world_gen_settings.dat (the dimension's type and generator) and loads through Paper's WorldCreator; groups are swapped in nms/PlayerGroups.java inside the player's own vanilla file, so every group saves in the same write (no new way to dupe items); entities: nms/PlacedEntities.java marks each one with its world's current cycle (a random token, in the entity's plugin data as lullaby:placed) and removes any with an old token when it is seen (the scan at start and reload, Paper's EntitiesLoadEvent); its listeners exist only while some register_world{ } has entities
expert: Can fail | at load: an unknown field (the error lists the ones it takes), a bad name, the same world twice, an unknown generator, dimension, biome, block, gamerule or game mode, a gamerule value of the wrong kind, an entities entry blueprint{ } refuses or without a location, generator fields on the main world, mining_speed with custom_hardness off, the world is being copied right now, used after loading
expert: Reload | settings and functions change at once; generator changes on loaded worlds wait for their next load
expert: Time limit | not checked: it does no work in the game while loading
status: unconfirmed
]]
function lib.register_world(a)
	local example = 'register_world{ "arena", game_mode = "adventure" }'
	needs_table(a, "register_world{}", example)
	-- FORMAT: register_world{} after loading
	if not I.loading then error("register_world{} works only while scripts load (at the top of a file)", 2) end
	local name = world_at(a, 1, "register_world{}", "id", example)
	I.only(a, "register_world{}", REGISTER_TAKES, 2)
	local id = J.world_full_id(name, "register_world{}")
	for _, key in ipairs({ "entering", "leaving", "mining_speed" }) do
		-- FORMAT: entering, leaving or mining_speed that isn't a function
		if a[key] ~= nil and type(a[key]) ~= "function" then
			error("register_world{}: " .. key .. " must be a function, got " .. I.type_name(a[key]), 2)
		end
	end
	-- FORMAT: mining_speed while the games mine by themselves
	if a.mining_speed ~= nil and not I.custom_hardness then
		error("register_world{}: mining_speed needs custom_hardness = true in the config (while it is off, the players'"
			.. " games mine by themselves, the vanilla way)", 2)
	end
	for _, key in ipairs({ "marks", "blocks", "gamerules" }) do
		-- FORMAT: marks, blocks or gamerules that isn't a plain table
		if a[key] ~= nil and (type(a[key]) ~= "table" or meta_of(a[key]) ~= nil) then
			error("register_world{}: " .. key .. " must be a table { ... }, got " .. I.type_name(a[key]), 2)
		end
	end
	local info = debug_getinfo(2, "Sl")
	local file, line = info.source:sub(2), tostring(info.currentline)
	if a.blocks then
		for block, fields in next, a.blocks do
			-- FORMAT: a blocks entry of the wrong kind
			if type(block) ~= "string" or type(fields) ~= "table" or meta_of(fields) ~= nil then
				error("register_world{}: blocks takes { [\"stone\"] = { hardness = 1 }, ... }, got " .. I.type_name(block)
					.. " = " .. I.type_name(fields), 2)
			end
			-- FORMAT: world in a register_world blocks entry
			if fields.world ~= nil then error("register_world{}: blocks: " .. block .. " takes no world (it is this world)", 2) end
			I.block_decl(block, fields, file, line, id)
		end
	end
	local placed, spots = {}, {}
	if a.entities ~= nil then
		-- FORMAT: entities that isn't a plain table
		if type(a.entities) ~= "table" or meta_of(a.entities) ~= nil then
			error("register_world{}: entities must be a table { name = { blueprint = b, location = vec3 }, ... }, got "
				.. I.type_name(a.entities), 2)
		end
		local names = {}
		for name in next, a.entities do
			-- FORMAT: an entities key that isn't a name
			if type(name) ~= "string" then
				error("register_world{}: entities takes names as keys ({ spawn_pig = { ... } }), got " .. I.type_name(name), 2)
			end
			names[#names + 1] = name
		end
		table.sort(names) -- the order they are made in
		for i = 1, #names do
			local name = names[i]
			local p, where = a.entities[name], "entities." .. name
			-- FORMAT: an entities entry that isn't a plain table
			if type(p) ~= "table" or meta_of(p) ~= nil then
				error("register_world{}: " .. where .. " must be a table { blueprint = b, location = vec3 }, got "
					.. I.type_name(p), 2)
			end
			-- FORMAT: an entities entry with both or neither of blueprint and type
			if (p.blueprint == nil) == (p.type == nil) then
				error("register_world{}: " .. where .. ": give blueprint = b or type = \"pig\" (one of them)", 2)
			end
			-- FORMAT: an entities entry without a location
			if p.location == nil then error("register_world{}: " .. where .. ".location is missing (a vec3 or a location)", 2) end
			-- FORMAT: an entities entry's spawned that isn't a function
			if p.spawned ~= nil and type(p.spawned) ~= "function" then
				error("register_world{}: " .. where .. ".spawned must be a function, got " .. I.type_name(p.spawned), 2)
			end
			local at = spawn_of(p.location, where .. ".location")
			local fields = {}
			for k, v in next, p do
				if k ~= "blueprint" and k ~= "location" and k ~= "spawned" then fields[k] = v end
			end
			fields.from = p.blueprint
			-- blueprint{ } checks the blueprint, the type and every other field now, so a mistake shows at this line
			local ok, bp = pcall(lib.blueprint, fields)
			if not ok then
				-- FORMAT: an entities entry that blueprint{ } refused (its message without file and line)
				error("register_world{}: " .. where .. ": " .. (tostring(bp):gsub("^[^\n:]+:%d+: ", "")), 2)
			end
			placed[name] = { blueprint = bp, at = at, spawned = p.spawned }
			spots[#spots + 1] = { name, at[1], at[2], at[3] }
		end
	end
	declared[#declared + 1] = {
		id = id, generator = a.generator, dimension = a.dimension, biome = a.biome, layers = a.layers, seed = a.seed,
		structures = a.structures, load = a.load, game_mode = a.game_mode, inventory = a.inventory,
		gamerules = a.gamerules, forced_spawn = spawn_of(a.forced_spawn),
		has_entering = a.entering ~= nil, has_leaving = a.leaving ~= nil, entities = spots[1] and spots or nil,
		file = file, line = line,
	}
	own[id] = { marks = a.marks and deep_copy(a.marks) or {}, entering = a.entering, leaving = a.leaving,
		mining_speed = a.mining_speed, entities = placed }
end

-- After all scripts loaded (before register_block{ }s apply): Java applies every registration at once.
function I.worlds_declared()
	local problems = J.worlds_declare(I.wire(declared))
	registered, own, declared = own, {}, {}
	for l in problems:gmatch("[^\n]+") do
		local kind, file, at, message = l:match("^([^\t]*)\t([^\t]*)\t([^\t]*)\t(.*)$")
		J.report(kind, file, tonumber(at) or -1, "register_world{}", message)
	end
end

-- The registration a world follows (its own or its template's); nil if none.
local function registration(id)
	return registered[J.world_rule_id(id)]
end

-- world.marks and world.template (data.lua's world __index asks here).
function I.world_rule_field(w, key)
	local id = tostring(w)
	if key == "marks" then
		local r = registration(id)
		return r and deep_copy(r.marks) or nil
	end
	local t = J.world_template(id)
	return t ~= "" and I.world_by_id(t) or nil
end

-- Java: a player got into (or is leaving) a world whose registration has that function: it runs as a task.
function I.world_event(kind, uuid, world, other, cause)
	local r = registration(world)
	local f = r and r[kind]
	if not f then return end
	local event = { player = I.player_by_uuid(uuid), world = I.world_by_id(world), cause = cause }
	if kind == "entering" then event.from = other and I.world_by_id(other) or nil
	else event.to = other and I.world_by_id(other) or nil end
	-- FORMAT: via line of a register_world{} entering or leaving function
	I.start_task(f, { event, n = 1 }, "register_world{} " .. kind .. " " .. world)
end

-- Java (nms/PlacedEntities.java): a placed entity of register_world{ entities = } is made now, once per cycle of its
-- world (the scripts load, the world loads). A normal summon{ }; Java marks it right after with the cycle, so a copy
-- left from an earlier cycle is removed when it is seen. Then its spawned function runs as a task.
function I.placed_spawn(world, name)
	local r = registration(world)
	local p = r and r.entities[name]
	if not p then return end
	local w, at = I.world_by_id(world), p.at
	local e = lib.summon{
		blueprint = p.blueprint,
		location = lib.location(w, lib.vec3(at[1], at[2], at[3]), I.new_yaw_pitch(at[4], at[5])),
	}
	if e == nil then return end -- refused (peaceful, a cancelled spawn event): not tried again until the next cycle
	J.placed_mark(slot_of[e], world, name)
	if p.spawned then
		-- FORMAT: via line of a placed entity's spawned function
		I.start_task(p.spawned, { { entity = e, world = w, name = name }, n = 1 },
			"register_world{} entities." .. name .. " spawned")
	end
end

-- ---------------------------------------------------------------------------------------------------------------
-- mining_speed (nms/BreakSpeed.java, with custom_hardness on): every tick for each player mining
-- ---------------------------------------------------------------------------------------------------------------

-- Vanilla's formula written out by hand (Player.getDestroySpeed and BlockBehaviour.getDestroyProgress, Minecraft
-- 26.3; jft's yes 2026-11-29): used in every world whose register_world{ } has no mining_speed. The guide page
-- guide_mining (tools/docs/guide.txt) shows the same text: change both together, and on a Minecraft update that
-- changes mining.
local function vanilla_mining_speed(m)
	if m.hardness == -1 then return 0 end
	local speed = m.tool_speed
	if speed > 1 then speed = speed + m.mining_efficiency end
	if m.haste > 0 then speed = speed * (1 + m.haste * 0.2) end
	if m.mining_fatigue > 0 then speed = speed * 0.3 ^ m.mining_fatigue end
	speed = speed * m.block_break_speed
	if m.eyes_in_water then speed = speed * m.submerged_mining_speed end
	if not m.on_ground then speed = speed / 5 end
	return speed / m.hardness / (m.correct_tool_for_drops and 30 or 100)
end

local MINING_HAS = "player, block, state, hardness, tool_speed, correct_tool_for_drops, mining_efficiency, haste, "
	.. "mining_fatigue, block_break_speed, submerged_mining_speed, eyes_in_water, on_ground"
-- m.helth is an error naming what m has, not nil (as on every Lullaby value)
local MINING_META = {
	__index = function(_, key) I.no_field("mining_speed's m", key, MINING_HAS, 2) end, -- FORMAT: kind in the message
	__metatable = false,
}

local mining_origin -- the via line of the mining_speed running now
local function mining_error(message)
	I.report("error", nil, 2, message, mining_origin)
	return message
end

-- Java (LuaRuntime.miningSpeed): one player mining one block. Gives the progress per tick, 0 or more (math.huge: at
-- once); an error or an unusable result is reported (red, repeats collapsed) and gives 0: that block doesn't break.
function I.mining_speed(uuid, world, x, y, z, state, hardness, tool_speed, correct, efficiency, haste, fatigue,
		break_speed, submerged, in_water, on_ground)
	local r = next(registered) ~= nil and registration(world) or nil -- no register_world{ }: no call into Java
	local f = r and r.mining_speed or vanilla_mining_speed
	local m = setmetatable({
		player = I.player_by_uuid(uuid),
		block = I.block_at(world, x, y, z),
		state = I.block_state_by_id(state),
		hardness = hardness,
		tool_speed = tool_speed,
		correct_tool_for_drops = correct,
		mining_efficiency = efficiency,
		haste = haste,
		mining_fatigue = fatigue,
		block_break_speed = break_speed,
		submerged_mining_speed = submerged,
		eyes_in_water = in_water,
		on_ground = on_ground,
	}, MINING_META)
	mining_origin = "register_world{} mining_speed " .. world -- FORMAT: via line of a mining_speed function
	local ok, result = xpcall(f, mining_error, m)
	if not ok then return 0 end
	-- NaN (0 / 0: no speed on a block of hardness 0) never reaches 1, as in vanilla: no progress, no error
	if result ~= result then return 0 end
	if type(result) ~= "number" or result < 0 then
		local info = debug_getinfo(f, "S")
		-- FORMAT: a mining_speed function gave something else than a number of 0 or more
		J.report("error", info.source:sub(2), info.linedefined, mining_origin,
			"mining_speed must give a number of 0 or more, got " .. I.to_text(result))
		return 0
	end
	return result
end

local LOAD_TAKES = I.takes(1)
--[[doc
name: load_world{ }
kind: doing
group: Worlds
words: open start world folder map arena
syntax: load_world{ text | world } → world
lead: Loads a world from its folder and gives it. A world that is loaded already is given as it is.
arg: 1 | text · world | The world's name ("arena_7"); worlds( ) lists them.
returns: world
try: /lullaby run load_world{ "try_flat" }
note: The server stands still while the world loads (short for a finished map). Worlds made with another environment than the overworld's (a nether-like world from another plugin) load as overworld-like.
expert: Thread | main thread, like every script
expert: Cost | the server stands still while it loads: 0.05–0.5 s (guess, not measured)
expert: Under the hood | Paper's WorldCreator without settings: the generator comes from the world itself
expert: Can fail | an unknown field (the error lists the ones it takes), a bad name, no such world, the world is being copied right now
expert: Reload | the world stays loaded
expert: Time limit | checked: it calls into the game, so a script over script_time_limit stops here with the normal red error
status: unconfirmed
]]
function lib.load_world(a)
	local example = 'load_world{ "arena" }'
	needs_table(a, "load_world{}", example)
	local name = world_at(a, 1, "load_world{}", "id", example)
	I.only(a, "load_world{}", LOAD_TAKES, 2)
	return I.world_by_id(J.world_load(name))
end

local UNLOAD_TAKES = I.takes(1, "move_to", "save")
--[[doc
name: unload_world{ }
kind: doing
group: Worlds
words: close stop world arena map
syntax: unload_world{ text | world, move_to = location, save = boolean } → boolean
lead: Moves every player in the world to move_to, then unloads it. Gives false if it wasn't loaded.
arg: 1 | text · world | The world's name, or the world.
arg: move_to? | location | Where its players go. Default: the main world's spawn.
arg: save? | boolean | Default true. false throws away every change since the last save.
returns: boolean
try: /lullaby run unload_world{ "try_flat" }
note: The main world can't be unloaded. A world_unload handler that cancels the event keeps the world loaded: then this is an error.
expert: Thread | main thread, like every script
expert: Cost | the server stands still while it saves: 0.05–1 s (guess, not measured)
expert: Under the hood | players are teleported, then Paper's unloadWorld
expert: Can fail | an unknown field (the error lists the ones it takes), a bad name, the main world, move_to in that same world or in a world that isn't loaded, a cancelled world_unload
expert: Reload | nothing to undo
expert: Time limit | checked: it calls into the game, so a script over script_time_limit stops here with the normal red error
status: unconfirmed
]]
function lib.unload_world(a)
	local example = 'unload_world{ "arena" }'
	needs_table(a, "unload_world{}", example)
	local name = world_at(a, 1, "unload_world{}", "world", example)
	I.only(a, "unload_world{}", UNLOAD_TAKES, 2)
	local save = a.save
	-- FORMAT: unload_world{} save of the wrong kind
	if save ~= nil and type(save) ~= "boolean" then
		error("unload_world{}: save must be true or false, got " .. I.type_name(save), 2)
	end
	return J.world_unload(name, save ~= false,
		place(a.move_to, "unload_world{}"))
end

local COPY_TAKES = I.takes(2, "regions", "seed")
--[[doc
name: copy_world{ }
kind: doing
group: Worlds
words: duplicate clone instance arena map template reset
syntax: copy_world{ text | world, text, regions = boolean, seed = number | text }
lead: Copies a world into a new one and waits until the copy is done. Everything comes along: blocks, entities, the generator and the world's settings. Load the copy with load_world{ }. The copy follows the register_world{ } of the world it was copied from (world.template gives that world).
arg: 1 | text · world | The world to copy (from). It must be unloaded (a loaded world may be half saved).
arg: 2 | text | The new world's name (to). It must not exist.
arg: regions? | boolean | Default true. false leaves the terrain out (blocks, entities, beds and villager jobs): the copy generates new terrain with its generator, everything else (settings, world.data, gamerules) comes along.
arg: seed? | number · text | Another seed for the copy's new terrain (with regions = false: all of it).
returns: nothing
try: /lullaby run copy_world{ "try_flat", "try_copy" }
note: Only inside a task (an event handler, a command function or run{ }), because it waits. The server doesn't stand still: another thread copies. Until it is done, both names can't be loaded, copied or deleted. If the server stops or crashes during a copy, the new world isn't there (no half copies).
example:
  copy_world{ "map_castle", "arena_7" }

  -- a fresh survival game from the same settings, other terrain
  copy_world{
    "survival_template",
    "game_3",
    regions = false,
    seed = 999,
  }
expert: Thread | the files are copied on a worker thread ("Lullaby world files"); the task waits on the main thread
expert: Cost | no lag; the wait is about 0.1–1 s per 100 MB (guess, not measured)
expert: Under the hood | the folder is copied into plugins/lullaby/temp and moved into place when complete; Paper's data/paper/metadata.dat (the world's UUID) is left out, or Paper would refuse the copy as a duplicate; regions = false leaves out the region, entities and poi folders; the template is named in lullaby_template.txt in the copy; a new seed goes into its world_gen_settings.dat
expert: Can fail | an unknown field (the error lists the ones it takes), outside a task, a bad name, from is loaded or doesn't exist, to exists, from and to are the same, either is being copied right now, the disk (the error says what failed)
expert: Reload | the waiting task ends; the copy still finishes
expert: Time limit | checked: it calls into the game; waiting doesn't count
status: unconfirmed
]]
function lib.copy_world(a)
	local example = 'copy_world{ "map", "arena_1" }'
	needs_table(a, "copy_world{}", example)
	local from = world_at(a, 1, "copy_world{}", "from", example)
	local to = world_at(a, 2, "copy_world{}", "to", example)
	I.only(a, "copy_world{}", COPY_TAKES, 2)
	-- FORMAT: copy_world{} outside a task
	if not I.can_wait() then
		error("copy_world{} waits until the copy is done, so it only works inside a task (an event handler, a command or run{})", 2)
	end
	local job = J.world_copy(I.wire({ from = from, to = to, regions = a.regions, seed = a.seed }))
	local result = J.world_job(job)
	while result == nil do
		lib.wait("1t")
		result = J.world_job(job)
	end
	if result ~= "" then error(result, 2) end
end

local DELETE_TAKES = I.takes(1, "move_to")
--[[doc
name: delete_world{ }
kind: doing
group: Worlds
words: remove erase destroy world folder arena map
syntax: delete_world{ text | world, move_to = location }
lead: Deletes a world: it is gone from the server at once, and its name is free again. A loaded one is unloaded first (not saved) and its players go to move_to.
arg: 1 | text · world | The world's name, or the world.
arg: move_to? | location | Where its players go. Default: the main world's spawn.
returns: nothing
try: /lullaby run delete_world{ "try_flat" }
note: Last chance: until the next server start, the world waits in plugins/lullaby/temp as "arena_7 (deleted 2026-11-22 21.30.05)". To get it back, move that folder into world/dimensions/minecraft, rename it to its old name and load_world{ } it. The next start deletes it for good. Works on every world except the main one, also the nether, the end and worlds made by hand or by other plugins.
expert: Thread | main thread; temp is emptied at the next start on a worker thread ("Lullaby world files")
expert: Cost | quick: the folder is only moved (guess 1–10 ms, not measured); its disk space is freed at the next start
expert: Under the hood | the folder is moved whole into plugins/lullaby/temp; the next start deletes everything there
expert: Can fail | an unknown field (the error lists the ones it takes), a bad name, the main world, no such world, the world is being copied right now, a cancelled world_unload, the disk
expert: Reload | nothing to undo
expert: Time limit | checked: it calls into the game, so a script over script_time_limit stops here with the normal red error
status: unconfirmed
]]
function lib.delete_world(a)
	local example = 'delete_world{ "arena_1" }'
	needs_table(a, "delete_world{}", example)
	local name = world_at(a, 1, "delete_world{}", "id", example)
	I.only(a, "delete_world{}", DELETE_TAKES, 2)
	J.world_delete(name, place(a.move_to, "delete_world{}"))
end

local MODIFY_WORLD_TAKES = I.takes(1, "difficulty", "spawn", "gamerules")
--[[doc
name: modify_world{ }
kind: doing
group: Worlds
words: change world difficulty spawn gamerule gamerules setworldspawn
sets: world
syntax: modify_world{ text | world, difficulty = text, spawn = location, gamerules = { ... } } → boolean
lead: Changes a loaded world: the same names as the fields you read (world.difficulty, world.spawn, world.gamerules). Every value is checked before anything changes. Gives false if the world isn't loaded.
arg: 1 | text · world | The world's name, or the world.
arg: difficulty? | text | "peaceful", "easy", "normal" or "hard", for this world only (Paper keeps one per world).
arg: spawn? | location | The world spawn, as /setworldspawn: the block the position is in, with the location's yaw and pitch.
arg: gamerules? | table | Gamerules to change, by id: { keep_inventory = true, random_tick_speed = 0 }. Others stay. A world with a register_world{ } gets that one's gamerules again when it loads.
returns: boolean
try: /lullaby run modify_world{ me.world, gamerules = { do_daylight_cycle = false } } print(me.world.gamerules.do_daylight_cycle)
example:
  modify_world{
      "arena",
      difficulty = "hard",
      gamerules = {
          keep_inventory = true,
          spawn_mobs = false,
      },
  }
expert: Thread | main thread, like every script
expert: Cost | 1–20 µs (guess, not measured)
expert: Under the hood | Paper's World.setDifficulty (vanilla has one difficulty for every world), vanilla's ServerLevel.setRespawnData and GameRules.set (the same as /gamerule, which tells the players' games)
expert: Can fail | an unknown field (the error lists the ones it takes), nothing to change, a bad name, an unknown gamerule (with close names), a value of the wrong kind
expert: Reload | changes stay (saved with the world)
expert: Time limit | checked: it calls into the game, so a script over script_time_limit stops here with the normal red error
status: unconfirmed
]]
function lib.modify_world(a)
	local example = 'modify_world{ "arena", difficulty = "hard" }'
	needs_table(a, "modify_world{}", example)
	local name = world_at(a, 1, "modify_world{}", "world", example)
	I.only(a, "modify_world{}", MODIFY_WORLD_TAKES, 2)
	local w = lib.world(name)
	-- FORMAT: modify_world{} world that is not loaded
	if w == nil then error("modify_world{}: the world \"" .. name .. "\" isn't loaded", 2) end
	local t = { world = slot_of[w], difficulty = a.difficulty, gamerules = a.gamerules }
	if a.spawn ~= nil then
		-- FORMAT: modify_world{} spawn of the wrong kind
		if I.type_name(a.spawn) ~= "location" then error("modify_world{}: spawn must be a location, got " .. I.type_name(a.spawn), 2) end
		t.spawn = { place(a.spawn, "modify_world{}") }
	end
	return J.world_modify(I.wire(t))
end
