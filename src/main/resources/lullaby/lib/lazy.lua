-- Lullaby library: codec values and the wire.
--
-- THE WIRE: tables cross to Java as bytes in LuaJIT's own serialization format (string.buffer encode/decode, done in
-- C), read and written by Wire.java. Small values (block_pos, vec3, ...), objects and text components inside a table
-- are tagged by their metatable (the KINDS list, read from nms/Codecs.java, its owner), so Java knows what they are
-- without a Lua loop. Java turns the tables into vanilla codec input (LuaOps.java).
--
-- LAZY VALUES: a small Lua table standing for an unchangeable Java copy (in a slot, see core.lua). A part loads
-- whole on its first touch, as a real Lua table; parts never touched go back to Java as "unchanged" (free).
--   item_stack(x)    x: an item_stack (gives a copy), vanilla item text "diamond_sword[damage=5]", or a codec table
--                    { id = , count = , components = } (vanilla's ItemStack codec). The empty stack is nil.
--                    it.id, it.count, it.components (read and write; your copy). As vanilla as possible: no checks
--                    of Lullaby's own.
--   it.components    EXACTLY vanilla's patch: only the changes against the item type's defaults, keys as vanilla
--                    writes them ("minecraft:custom_name"); a removed default is "!minecraft:food" = {}. Short keys
--                    work too (it.components.custom_name, it.components["!food"] = {}): a lookup only, nothing is
--                    added. Strings are literal text, as vanilla (no markup anywhere in Lullaby).
--   tostring(it)        vanilla's item text with the changed components, then the count unless 1 (as /give takes it)
--   a == b           vanilla's ItemStack.matches (same item, count and components)
--   text_component(x)  text (literal), codec table, list of parts, { raw = /tellraw text } or text_component -> a
--                    PLAIN changeable table in vanilla's codec shape (c.text, c.color, c.extra, ...; strings
--                    literal). tostring(c) gives vanilla's JSON text (raw = reads it back); == compares that. A
--                    show_item hover holds item = <item_stack>.
--   from_json(text, "item_stack")  datapack JSON with vanilla's own meaning.
--   pairs, next      Lullaby's own: on a lazy value they load every part first; on other tables plain Lua.
local J, lib, I = ...

local buffer = require("string.buffer")
-- LuaJIT's 64-bit whole numbers (vanilla longs above 2^53) can only be DECODED from the wire once ffi's type state
-- exists. The library loads it for itself; scripts still get no ffi.
require("ffi")
local type, error, setmetatable, rawget, rawset, raw_next, pcall, tostring =
	type, error, setmetatable, rawget, rawset, next, pcall, tostring
-- Private copies: scripts get the real string table and could change it for everyone.
local find, sub, gsub, format = string.find, string.sub, string.gsub, string.format
local kind_by_meta, slot_of = I.kind_by_meta, I.slot_of
local meta_of = I.debug_getmetatable

-- Java owns the kind list (KINDS in nms/Codecs.java); Java gets the 0-based index of a kind on the wire.
local KINDS = {}
for name in string.gmatch(J.wire_kinds(), "[^\n]+") do KINDS[#KINDS + 1] = name end

-- Each kind's metatable, in KINDS order. Built once after the whole library has loaded (I.check_kinds, from
-- I.setup): a Java kind without a Lua side is a Lullaby bug and stops the load instead of quietly never matching.
local function kind_metas()
	local by_name = {}
	for meta, name in raw_next, kind_by_meta do by_name[name] = meta end
	for name, meta in raw_next, I.object_meta do by_name[name] = meta end
	local metas, missing = {}, {}
	for i = 1, #KINDS do
		metas[i] = by_name[KINDS[i]]
		if not metas[i] then missing[#missing + 1] = KINDS[i] end
	end
	return metas, missing
end

-- item_stacks inside a table (a show_item hover's item = ...) need their CURRENT Java slot on the wire: mark() finds
-- them (each table visited once, so loops can't hang it), puts the slot at it[true] for the encoder and remembers
-- what to undo. Small values (vec3, ...) are not looked into, so a list of 4096 vec3 costs one check per entry.
-- An item_type inside a table goes as its id (item text, which Java takes wherever it takes an item): mark() puts
-- the id in its place and remembers the swap in `swapped` (table, key, item_type, ...) to put it back.
local marked, helpers, seen, swapped = {}, {}, {}, {}
I.wire_swap = I.wire_swap or {} -- metatable -> function(value): what goes on the wire in its place (entities.lua)
local ITEM -- set below
local function mark(t, level)
	seen[t] = true
	if level > 100 then return end -- the encoder reports "too deep"
	for key, value in raw_next, t do
		if type(value) == "table" and not seen[value] then
			local meta = meta_of(value)
			if meta == I.TYPE_META or I.wire_swap[meta] then
				-- an item_type goes as its id; a texture as its base64 text, a profile as its table (entities.lua)
				local n = #swapped
				swapped[n + 1], swapped[n + 2], swapped[n + 3] = t, key, value
				local swap = I.wire_swap[meta]
				rawset(t, key, swap and swap(value) or rawget(value, 1)) -- changing an existing key's value while traversing is allowed
			elseif meta == ITEM then
				seen[value] = true
				local slot, helper = I.item_java(value)
				rawset(value, true, slot)
				marked[#marked + 1] = value
				if helper then helpers[#helpers + 1] = helper end
			elseif meta == nil or kind_by_meta[meta] == "text_component" or kind_by_meta[meta] == "components" then
				mark(value, level + 1)
			end
		end
	end
end

function I.check_kinds()
	local _, missing = kind_metas()
	-- FORMAT: Java and Lua disagree on the wire's kinds (a bug in Lullaby, not in a script)
	if #missing > 0 then error("Lullaby bug: wire kinds without a Lua side: " .. table.concat(missing, ", "), 0) end
end

local depth = 0 -- I.wire calls itself while marking (a changed item_stack is built through the wire)
local encoder
-- Any Lua value as wire bytes. Errors (functions, coroutines, tables inside themselves, too deep) say what failed.
-- Helper copies of changed item_stacks inside stay alive until the next outer I.wire call: send the bytes first.
function I.wire(value)
	if not encoder then encoder = buffer.new({ metatable = (kind_metas()) }) end
	if depth == 0 then
		for i = #helpers, 1, -1 do I.release(helpers[i]); helpers[i] = nil end
	end
	depth = depth + 1
	local first, first_swap = #marked + 1, #swapped + 1
	local ok, err = true, nil
	if type(value) == "table" then ok, err = pcall(mark, value, 1) end
	local bytes
	if ok then
		encoder:reset()
		ok, err = pcall(encoder.encode, encoder, value)
		if ok then bytes = encoder:get() end
	end
	for i = #marked, first, -1 do rawset(marked[i], true, nil); marked[i] = nil end
	for i = #swapped - 2, first_swap, -3 do
		rawset(swapped[i], swapped[i + 1], swapped[i + 2])
		swapped[i], swapped[i + 1], swapped[i + 2] = nil, nil, nil
	end
	depth = depth - 1
	if depth == 0 then for t in raw_next, seen do seen[t] = nil end end
	if not ok then
		err = gsub(tostring(err), "^[^:]*:%d+: ", "")
		-- FORMAT: a table that holds itself, or is too deep, sent to the game
		if find(err, "too deep", 1, true) then
			err = "the table holds itself (a loop) or is nested more than 100 levels deep"
		end
		error(err, 0)
	end
	if #bytes > 1048576 then encoder:free() end -- don't keep a huge buffer until reload
	return bytes
end

-- ---------------------------------------------------------------------------------------------------------------
-- components: vanilla's patch as a plain table; short keys are looked up with "minecraft:" in front.
-- ---------------------------------------------------------------------------------------------------------------

local function full_key(key)
	if type(key) ~= "string" or find(key, ":", 1, true) then return nil end
	if sub(key, 1, 1) == "!" then return "!minecraft:" .. sub(key, 2) end
	return "minecraft:" .. key
end

local COMPONENTS = {
	__index = function(t, key)
		local full = full_key(key)
		if full then return rawget(t, full) end
		return nil
	end,
	__newindex = function(t, key, value) rawset(t, full_key(key) or key, value) end,
	__metatable = false,
}

-- A plain table given as it.components becomes a COMPONENTS table, short keys turned into full ids.
local function as_components(t)
	if meta_of(t) == COMPONENTS then return t end
	local result = setmetatable({}, COMPONENTS)
	for key, value in raw_next, t do result[key] = value end
	return result
end
kind_by_meta[COMPONENTS] = "components"

-- ---------------------------------------------------------------------------------------------------------------
-- item_stack
-- ---------------------------------------------------------------------------------------------------------------

ITEM = { __metatable = false }
kind_by_meta[ITEM] = "item_stack"
local loaded = setmetatable({}, { __mode = "k" })   -- item_stack -> { part = true } for parts read or written
local written = setmetatable({}, { __mode = "k" })  -- item_stack -> { part = true } for parts set by the script
local original = setmetatable({}, { __mode = "k" }) -- item_stack -> components as wire bytes right after loading

local PARTS = {
	id = J.item_id,
	count = J.item_count,
	components = function(slot) return setmetatable(buffer.decode(J.item_components(slot)), COMPONENTS) end,
}
-- FORMAT: a script writes an unknown item_stack field
local NO_FIELD = "item_stack has no field %s (id, count, components)"

-- A new item_stack for a fresh Java slot; nil (and the slot freed) for the empty stack.
local function new_item(slot)
	local it = setmetatable({}, ITEM)
	I.give_slot(it, slot)
	if J.item_empty(slot) then return nil end -- `it` is dropped: its slot is freed with it
	loaded[it], written[it] = {}, {}
	return it
end
I.new_item = new_item

ITEM.__index = function(it, key)
	local load = PARTS[key]
	if not load then
		if key == "type" then return lib.item_type(it.id) end -- read fresh: it.id can change
		I.no_field("item_stack", key, "id, count, components, type", 2)
	end
	local parts = loaded[it]
	if parts[key] then return nil end -- set to nil by the script
	local value = load(slot_of[it])
	parts[key] = true
	-- The components table can be changed in place, which Lua can't see: keep its bytes now, compare later.
	if key == "components" then original[it] = I.wire(value) end
	rawset(it, key, value)
	return value
end

ITEM.__newindex = function(it, key, value)
	-- FORMAT: a script writes it.type
	if key == "type" then error("item_stack.type can't be changed: set it.id (it.id = t.id for an item_type t)", 2) end
	if not PARTS[key] then error(format(NO_FIELD, tostring(key)), 2) end
	if key == "components" and type(value) == "table" then value = as_components(value) end
	loaded[it][key] = true
	written[it][key] = true
	rawset(it, key, value)
end

-- The Java slot holding this stack as it is now: its own slot if nothing changed (reading alone changes nothing),
-- else a new copy built from the changed parts. Returns the slot and a helper object owning that new copy (nil if
-- none): the caller frees it with I.release right after its Java call.
-- Whether this part of a loaded item differs from the Java copy (reading alone changes nothing).
local function part_changed(it, part, value)
	local send = written[it][part]
	if part == "components" and not send and value ~= nil then send = I.wire(value) ~= original[it] end
	return send
end

-- Whether the script changed this item_stack since it was made (event lists use it to see a change).
function I.item_changed(it)
	for part in raw_next, loaded[it] do
		if part_changed(it, part, rawget(it, part)) then return true end
	end
	return false
end

function I.item_java(it)
	local changed, any = {}, false
	for part in raw_next, loaded[it] do
		local value = rawget(it, part)
		local send = part_changed(it, part, value)
		if send then
			-- FORMAT: a part set to nil
			if value == nil then error("item_stack: " .. part .. " can't be nil" .. (part == "components"
				and " (use {} for no changes)" or ""), 3) end
			changed[part] = value
			any = true
		end
	end
	if not any then return slot_of[it], nil end
	local slot = J.item_build(slot_of[it], I.wire(changed))
	local helper = setmetatable({}, ITEM) -- never seen by scripts
	I.give_slot(helper, slot)
	return slot, helper
end

-- Runs f(slot) with the item's current Java slot and frees any helper copy at once.
local function with_slot(it, f, other)
	local slot, helper = I.item_java(it)
	local ok, result = pcall(f, slot, other)
	if helper then I.release(helper) end
	if not ok then error(result, 0) end
	return result
end

ITEM.__tostring = function(it) return with_slot(it, J.item_text) end
-- tostring(it): /give's form, the item text and then the count unless 1 (item_stack( ) reads both)
I.text_forms[ITEM] = function(it)
	local count = it.count
	return ITEM.__tostring(it) .. (count ~= 1 and " " .. I.number_text(count) or "")
end

ITEM.__eq = function(a, b)
	if meta_of(a) ~= ITEM or meta_of(b) ~= ITEM then return false end
	return with_slot(a, function(sa) return with_slot(b, function(sb) return J.item_matches(sa, sb) end) end)
end

--[[doc
name: item_stack( )
kind: reading
group: Items
also: components
words: item give stack
syntax: item_stack( "diamond_sword[damage=5]" | table | item_stack | item_type )
lead: An item stack from vanilla's item text, a table { id = , count = , components = } (vanilla's ItemStack codec), a copy of another item stack, or one item of an item_type. The empty stack is nil. Each item stack is your own copy: changing it changes nothing in the game until you give it back.
arg: item | text · table · item_stack · item_type | The item.
returns: item_stack
field: id | text | The item's id, like "minecraft:diamond_sword". Can be changed.
set: id | it.id = "diamond_sword" (your copy)
field: count | number | How many. Can be changed.
set: count | it.count = 5 (your copy)
field: components | table | EXACTLY vanilla's patch: only the changes against the item type's defaults, keys as vanilla writes them ("minecraft:custom_name"); a removed default is ["!minecraft:food"] = { }. Short keys work too (it.components.custom_name). Can be changed, in place or as a whole table.
set: components | it.components = { ... } or it.components.custom_name = ... (your copy)
field: type | item_type | Its kind (item_type( ) of its id): the defaults, tags and class settings. Change the kind with it.id.
method: a == b | boolean | Vanilla's ItemStack.matches: same item, count and components.
expert: Thread | main thread, like every script
expert: Cost | 10–100 µs to make one; it.id 1–5 µs; it.components first touch 10–100 µs (guess, not measured)
expert: Under the hood | vanilla's item parser and ItemStack codec; a Java copy in a slot, parts load on first touch
expert: Can fail | unknown item or component, values vanilla's codec refuses (vanilla's message)
expert: Reload | item stacks are copies: they go with the Lua state
expert: Time limit | checked: it calls into the game, so a script over script_time_limit stops here with the normal red error
status: unconfirmed
]]
function lib.item_stack(x)
	local t = type(x)
	if t == "string" then
		-- "diamond 5": a count after the item text, as /give takes it (tostring(it) writes it so when not 1). Item text
		-- never ends in a space and a number of its own: an id has no spaces and components end with "]".
		local text, count = x:match("^(.-)%s+(%d+)$")
		local it = new_item(J.item_parse(text or x))
		if count and it then it.count = tonumber(count) end
		return it
	end
	if t == "table" then
		if meta_of(x) == ITEM then return with_slot(x, function(slot) return new_item(J.slot_copy(slot)) end) end
		if meta_of(x) == I.TYPE_META then return new_item(J.item_parse(rawget(x, 1))) end
		return new_item(J.item_from_table(I.wire(x)))
	end
	-- FORMAT: wrong argument for item_stack()
	error("item_stack needs item text like \"diamond_sword[damage=5]\", a table, an item_stack or an item_type, got "
		.. I.type_name(x), 2)
end

-- ---------------------------------------------------------------------------------------------------------------
-- text_component (text)
-- ---------------------------------------------------------------------------------------------------------------

-- A text_component is a plain Lua table in vanilla's codec shape ({ text = "Hi", color = "red", extra = { ... } }),
-- free to change; only the top table carries COMPONENT (for type_of, tostring and ==). Strings in it are literal text,
-- as vanilla reads them. A show_item hover holds item = <item_stack> instead of vanilla's flat id/count/components.
local function component_text(c) return J.component_text(I.wire(c)) end
local COMPONENT = {
	-- tostring(c): vanilla's JSON text, the form text_component{ raw = } takes back. A missing key is nil, as in a
	-- plain table (c.color of a component without a color).
	__tostring = component_text,
	__metatable = false,
}
COMPONENT.__eq = function(a, b)
	if meta_of(a) ~= COMPONENT or meta_of(b) ~= COMPONENT then return false end
	return component_text(a) == component_text(b)
end
kind_by_meta[COMPONENT] = "text_component"

-- Puts item_stacks where Java left a slot number ({ [true] = slot }) in show_item hovers.
local function items_in(t)
	if rawget(t, "action") == "show_item" then
		local ref = rawget(t, "item")
		if type(ref) == "table" and type(rawget(ref, true)) == "number" then rawset(t, "item", new_item(rawget(ref, true))) end
	end
	for _, value in raw_next, t do
		if type(value) == "table" and meta_of(value) == nil then items_in(value) end
	end
end

-- Java's answer (wire bytes, number of item slots in it) as a new component table.
local function new_component(bytes, items)
	local c = buffer.decode(bytes)
	if items > 0 then items_in(c) end
	return setmetatable(c, COMPONENT)
end
I.new_component = new_component

-- A codec table Java built inside a bigger tree (saved data, see data.lua) as a component.
function I.as_component(c)
	items_in(c)
	return setmetatable(c, COMPONENT)
end

-- Wire bytes from Java as Lua values (the other direction of I.wire).
I.decode = buffer.decode

-- text_component("Hi") is literal text ({ text = "Hi" }, no markup, plain Lua). A table goes through vanilla's codec,
-- which also reads a list ({ "Hi ", { text = "you", color = "red" } }: the first part, the rest as its extra).
-- { raw = text } alone is /tellraw's own reader (Java). A text_component gives a checked fresh copy.
--[[doc
name: text_component( )
kind: reading
group: Text
words: text format color bold json chat tellraw raw string component
syntax: text_component( "Hi" )   text_component{ text = "Hi", color = "red", ... }   text_component{ { ... }, { ... } }   text_component{ raw = '{"text":"Hi"}' }
lead: Colored text, in vanilla's own shape (the same as datapack JSON): { text = "Hi", color = "red", bold = true, extra = { ... } }. Text is literal, exactly as written ("<red>" shows as those letters), like /tellraw "Hi". Several parts go in a list: text_component{ { text = "Hi ", color = "gold" }, { text = "there" } } (plain text works as a part too: text_component{ "Hi ", { text = "there", color = "red" } }). raw = takes text exactly as /tellraw does, so you can paste from a text generator: raw = '{"text":"Hi","color":"red"}' (single quotes outside, because the JSON has double quotes inside; a Lua long string works too). tostring(c) gives that raw text back, so text_component{ raw = tostring(c) } makes it again. == compares the text.
arg: text | text · table · text_component | The text: a text (literal), one part { text = , color = , ... }, a list of parts, { raw = text } (/tellraw's form, alone), or a text_component (a fresh copy).
returns: text_component
example:
  local title = text_component{ text = "Boss", color = "red", bold = true, extra = { { text = " (angry)", color = "gray" } } }
  local line = text_component{ { text = "Hi ", color = "gold" }, "there" }
  local pasted = text_component{ raw = '["",{"text":"Shop","color":"green","bold":true}]' }
  print(tostring(title))
try: /lullaby run message{ player = me, text = text_component{ raw = '{"text":"Hello from Lullaby!","color":"gold"}' } }
expert: Thread | main thread, like every script
expert: Cost | text 1–3 µs (plain Lua), a table or raw 10–100 µs, tostring(c) 10–100 µs (guess, not measured)
expert: Under the hood | text: plain Lua, no Java; a table: vanilla's component codec; raw: vanilla's /tellraw reader (ComponentArgument: SNBT, which also reads JSON); the result is a plain Lua table
expert: Can fail | fields vanilla's codec refuses; raw text /tellraw refuses
expert: Reload | plain tables: they go with the Lua state
expert: Time limit | checked for a table and raw: it calls into the game, so a script over script_time_limit stops here with the normal red error
status: unconfirmed
]]
function lib.text_component(x)
	local t = type(x)
	if t == "string" then return setmetatable({ text = x }, COMPONENT) end
	if t == "table" then
		local raw = meta_of(x) == nil and rawget(x, "raw")
		if raw ~= nil and raw ~= false then
			-- FORMAT: text_component{ raw = } wrong
			if type(raw) ~= "string" then error("text_component: raw must be text, got " .. I.type_name(raw), 2) end
			local other = raw_next(x)
			if other == "raw" then other = raw_next(x, "raw") end
			if other ~= nil then error("text_component: raw = goes alone (found " .. tostring(other) .. " too)", 2) end
			return new_component(J.component_parse(raw))
		end
		return new_component(J.component_from_table(I.wire(x)))
	end
	-- FORMAT: wrong argument for text_component()
	error("text_component needs text, a table or a text_component, got " .. I.type_name(x), 2)
end


-- styled("<b>Hi</b> ", ...): tag text -> text_component. LINEAR: read left to right, each tag only switches a style
-- on or off (no tree, so <b><u>x</b>y</u> is fine), and every piece of text between tags becomes one part with the
-- styles on at that point. The arguments are ONE text (jft 2026-11-28): text and numbers are joined first, so a tag
-- may span arguments (styled("<click run ", cmd, ">go</click>")); a text_component argument sits where it is and
-- takes the styles on there. Variables are read too (the owner's choice). It never fails on the text: a tag it
-- doesn't know, a value it can't use (a bad item, an unknown entity) or a < without > is shown as written; closing
-- what isn't open does nothing; what isn't closed runs to the end. Vanilla owns the color names (TextColor, read once).
local STYLE_COLORS = {}
for name in string.gmatch(J.text_colors(), "[^\n]+") do STYLE_COLORS[name] = true end
-- tag -> vanilla's style field (jft 2026-11-28: obfuscated is <x>)
local STYLE_FLAGS = { b = "bold", i = "italic", u = "underlined", s = "strikethrough", x = "obfuscated" }
local FLAG_ORDER = { "b", "i", "u", "s", "x" }
-- Grouped tags (jft 2026-11-28): <group kind value> … </group>. Each kind is one of vanilla's actions and its field.
local CLICK = { run = { "run_command", "command" }, suggest = { "suggest_command", "command" },
	url = { "open_url", "url" }, copy = { "copy_to_clipboard", "value" }, page = { "change_page", "page" },
	dialog = { "show_dialog", "dialog" }, custom = { "custom", "id" } }
-- Tags whose value may hold > inside quotes or brackets (an item's text, a tooltip with tags).
local VALUE_TAGS = { click = true, hover = true, insert = true, shadow = true, font = true }

-- "#f00", "#ff0000" -> "#ff0000"; nil for anything else.
local function hex_color(name)
	if find(name, "^#%x%x%x$") then
		local r, g, b = sub(name, 2, 2), sub(name, 3, 3), sub(name, 4, 4)
		return "#" .. r .. r .. g .. g .. b .. b
	end
	if find(name, "^#%x%x%x%x%x%x$") then return name end
	return nil
end

-- An id vanilla takes: "alt", "minecraft:uniform", "mypack:fonts/big" (lowercase, as vanilla's Identifier).
local function valid_id(id)
	return find(id, "^[%l%d_.%-]+:[%l%d_.%-/]+$") ~= nil or find(id, "^[%l%d_.%-/]+$") ~= nil
end

-- Text vanilla allows in chat commands (ExtraCodecs.CHAT_STRING): no § and no control characters.
local function chat_text(s)
	return not find(s, "[%z\1-\31\127]") and not find(s, "\194\167", 1, true)
end

-- '...' or "..." around a value: taken off.
local function unquote(v)
	local q = sub(v, 1, 1)
	if (q == "'" or q == '"') and #v >= 2 and sub(v, -1) == q then return sub(v, 2, -2) end
	return v
end

-- Where the tag that starts at `open` ends: the first > outside quotes and brackets for value tags (an item's
-- "[custom_name='a>b']"), else the first >. A quote or bracket left open falls back to the first >.
local function tag_end(text, open, value_tag)
	local plain = find(text, ">", open + 1, true)
	if not value_tag or not plain then return plain end
	local quote, depth, i, n = nil, 0, open + 1, #text
	while i <= n do
		local c = sub(text, i, i)
		if quote then
			if c == "\\" then i = i + 1 elseif c == quote then quote = nil end
		elseif c == "'" or c == '"' then quote = c
		elseif c == "[" or c == "{" then depth = depth + 1
		elseif (c == "]" or c == "}") and depth > 0 then depth = depth - 1
		elseif c == ">" and depth == 0 then return i
		end
		i = i + 1
	end
	return plain
end

local read_styled -- (segments) -> list of parts; below

-- What one tag means, as { field, value } to switch on, or nil if styled( ) can't use it (then it shows as written).
local function tag_value(name, value)
	if name == "font" then
		local id = value and value:match("^(.-)%s*$")
		if id and valid_id(id) then return "font", id end
	elseif name == "insert" then
		if value then return "insertion", unquote(value) end
	elseif name == "shadow" then
		-- #rrggbb (opaque) or #rrggbbaa as vanilla's ARGB number (a whole number in Java's int range)
		local hex = value and value:match("^#(%x+)%s*$")
		if hex and (#hex == 6 or #hex == 8) then
			local rgb, alpha = tonumber(sub(hex, 1, 6), 16), #hex == 8 and tonumber(sub(hex, 7, 8), 16) or 255
			local argb = alpha * 16777216 + rgb
			return "shadow_color", argb >= 2147483648 and argb - 4294967296 or argb
		end
	elseif name == "click" then
		local kind, rest = (value or ""):match("^(%S+)%s*(.-)$")
		local action = kind and CLICK[kind]
		if not action or rest == "" then return nil end
		rest = unquote(rest)
		local event = { action = action[1] }
		if kind == "page" then
			local page = tonumber((rest:match("^(.-)%s*$")))
			if not page or page < 1 or page ~= math.floor(page) or page > 2147483647 then return nil end
			event.page = page
		elseif kind == "url" then
			rest = rest:match("^(.-)%s*$")
			if not find(rest, "^[Hh][Tt][Tt][Pp][Ss]?://[^%s]+$") then return nil end
			event.url = rest
		elseif kind == "dialog" or kind == "custom" then
			rest = rest:match("^(.-)%s*$")
			if not valid_id(rest) then return nil end
			event[action[2]] = rest
		else
			if (kind == "run" or kind == "suggest") and not chat_text(rest) then return nil end
			event[action[2]] = rest
		end
		return "click_event", event
	elseif name == "hover" then
		local kind, rest = (value or ""):match("^(%S+)%s*(.-)$")
		if not kind or rest == "" then return nil end
		rest = unquote(rest:match("^(.-)%s*$"))
		if kind == "text" then
			local parts = read_styled({ rest })
			return "hover_event", { action = "show_text", value = #parts == 1 and parts[1] or { text = "", extra = parts } }
		elseif kind == "item" then
			local ok, it = pcall(lib.item_stack, rest)
			if not ok then I.silent(it) end
			if ok and it then return "hover_event", { action = "show_item", item = it } end
		elseif kind == "entity" then
			local found, e = pcall(lib.entity, rest)
			if not found then I.silent(e); e = nil end
			if not e then
				local ok, p = pcall(lib.player, rest)
				if not ok then I.silent(p) end
				e = ok and p or nil
			end
			if e and e.uuid then
				local info = { action = "show_entity", id = e.type or "minecraft:player", uuid = e.uuid }
				local shown = I.kind_of[e] == "player" and e.name or e.custom_name
				if shown then info.name = shown end
				return "hover_event", info
			end
		end
	end
	return nil
end

-- The styles switched on, kept as a stack per field (closing goes back to what came before).
local STACKED = { "color", "font", "click_event", "hover_event", "insertion", "shadow_color" }
local CLOSES = { font = "font", insert = "insertion", shadow = "shadow_color", click = "click_event", hover = "hover_event" }

-- Reads segments (texts, already joined where they touched, and text_component tables) into parts.
read_styled = function(segments)
	local parts, stacks, on = {}, {}, {}
	for i = 1, #STACKED do stacks[STACKED[i]] = {} end
	local function style(part)
		for i = 1, #STACKED do
			local s = stacks[STACKED[i]]
			if s[#s] ~= nil then part[STACKED[i]] = s[#s] end
		end
		for i = 1, #FLAG_ORDER do
			if on[FLAG_ORDER[i]] then part[STYLE_FLAGS[FLAG_ORDER[i]]] = true end
		end
		return part
	end
	local pending, n = {}, 0
	local function flush()
		if n == 0 then return end
		parts[#parts + 1] = style({ text = table.concat(pending, "", 1, n) })
		n = 0
	end
	local function add(piece)
		if piece ~= "" then n = n + 1; pending[n] = piece end
	end
	-- One tag (the text between < and >); false if styled( ) can't use it.
	local function apply(tag)
		local closing = sub(tag, 1, 1) == "/"
		local name, value = (closing and sub(tag, 2) or tag):match("^(%S+)%s*(.-)$") -- spaces at the end stay: "<click suggest /msg >"
		if not name then return false end
		if value == "" then value = nil end
		if closing then
			if value then return false end
			local field = CLOSES[name] or ((STYLE_COLORS[name] or hex_color(name)) and "color")
			if STYLE_FLAGS[name] then flush(); on[name] = nil return true end
			if not field then return false end
			flush()
			local s = stacks[field]
			s[#s] = nil
			return true
		end
		if not value then
			if STYLE_FLAGS[name] then flush(); on[name] = true return true end
			local color = STYLE_COLORS[name] and name or hex_color(name)
			if color then flush(); local s = stacks.color; s[#s + 1] = color return true end
			if name == "r" then
				flush(); on = {}
				for i = 1, #STACKED do stacks[STACKED[i]] = {} end
				return true
			end
			return false
		end
		local field, v = tag_value(name, value)
		if not field then return false end
		flush()
		local s = stacks[field]
		s[#s + 1] = v
		return true
	end
	for k = 1, #segments do
		local text = segments[k]
		if type(text) == "table" then
			flush()
			-- a text_component argument: inside the styles on here (a part's children take its style)
			local wrapped = style({ text = "" })
			if raw_next(wrapped, raw_next(wrapped)) == nil and raw_next(wrapped) == "text" then
				parts[#parts + 1] = text
			else
				wrapped.extra = { text }
				parts[#parts + 1] = wrapped
			end
		else
			local at = 1
			while true do
				local open = find(text, "<", at, true)
				if not open then add(sub(text, at)) break end
				add(sub(text, at, open - 1))
				local word = text:match("^/?([%w_#]+)", open + 1)
				local close = tag_end(text, open, word and VALUE_TAGS[word])
				if not close then add(sub(text, open)) break end
				if apply(sub(text, open + 1, close - 1)) then
					at = close + 1
				else
					add("<") -- not a tag: the < is text, reading goes on right after it ("<<b>" is "<" then bold)
					at = open + 1
				end
			end
		end
	end
	flush()
	return parts
end

-- Parts as vanilla's codec checks them. A part made from tags that vanilla still refuses (a dialog id that doesn't
-- exist, ...) becomes its plain text with its colors and styles, so the tags never fail; a text_component argument is
-- never changed (it was checked when it was made; a plain table that is wrong is the script's error).
local EVENTS = { "click_event", "hover_event", "insertion", "shadow_color" }
local function checked(parts, made)
	local ok, bytes, items = pcall(J.component_from_table, I.wire({ text = "", extra = parts }))
	if ok then return new_component(bytes, items) end
	I.silent(bytes)
	for i = 1, #parts do
		if made[parts[i]] then
			local fine, problem = pcall(J.component_from_table, I.wire(parts[i]))
			if not fine then
				I.silent(problem)
				for e = 1, #EVENTS do parts[i][EVENTS[e]] = nil end
			end
		end
	end
	return new_component(J.component_from_table(I.wire({ text = "", extra = parts })))
end

--[[doc
name: styled( )
kind: reading
group: Text
words: format formatting color colour bold italic underline strikethrough obfuscated magic tags markup chat hex font hover tooltip click command url link copy insert shadow item entity
syntax: styled( text, ... ) → text_component
lead: Colored text written with tags: styled("<gold>Shop</gold> is <b>open</b>"). A tag switches a style on, its closing tag switches it off. Variables join in with .. or as more arguments: all arguments are one text, so a tag may even span them: styled("<click run ", command, ">do it</click>"). The result is a normal text_component, usable wherever text goes (message{ }, custom_name, display text).
arg: ... | text · number · text_component | The text with tags. Several arguments are joined into one text; a number is written exactly; a text_component (or a table) is put in where it stands and takes the styles that are on there.
returns: text_component
text:
  ## Reading order
  The text is read from left to right. Each tag only switches one thing on or off, so tags may overlap: `<b>bold <u>both</b> underlined</u> plain`. The text between two tags gets everything that is on at that point.
  ## Colors and styles
  - `<red>` … `</red>`: one of vanilla's 16 color names, as in /tellraw (`gold`, `dark_blue`, `light_purple`, ...). Hex: `<#f00>` or `<#ff0000>`. A new color covers the old one; closing it brings the old one back.
  - `<b>` bold, `<i>` italic, `<u>` underlined, `<s>` strikethrough, `<x>` obfuscated (the scrambling letters); each ends with `</b>`, `</i>`, ...
  - `<font alt>` … `</font>`: another font by its id (`alt`, `uniform`, `illageralt`, or a resource pack's own like `mypack:big`).
  - `<shadow #rrggbb>` or `<shadow #rrggbbaa>` … `</shadow>`: the text's shadow color (aa is how solid it is, `00` none).
  - `<r>`: everything off at once, also hover, click and insert.
  ## Hover: `<hover kind value>` … `</hover>`
  - `<hover text 'Tooltip with <red>tags'>` … : a tooltip, itself read with tags. Put it in quotes when it holds `>`.
  - `<hover item diamond_sword[damage=5]>` … : the item's tooltip, as in the inventory. Takes the item's text, so `"<hover item " .. tostring(it) .. ">"` shows any item_stack.
  - `<hover entity uuid>` … : an entity's or player's tooltip (name, type, UUID): `"<hover entity " .. tostring(e) .. ">"`.
  ## Click: `<click kind value>` … `</click>`
  - `run /spawn`: runs the command as the player who clicks (with their permissions).
  - `suggest /msg Steve `: puts the text into their chat line.
  - `url https://example.com`: asks to open the link (http and https only).
  - `copy text`: copies the text.
  - `page 3`: turns a book to that page.
  - `dialog id`: opens a dialog of the server (a datapack's).
  - `custom id`: sends a custom click to the server (vanilla's custom action, without payload).
  ## Insert: `<insert text>` … `</insert>`
  Shift-click puts the text into the clicker's chat line.
  ## Never an error
  A tag styled( ) doesn't know (`<bold>`, `<3`) or can't use (an item that doesn't exist, an entity that isn't there, a url without http) shows as written, so a typo shows up in the chat instead of stopping the script. A value only the game can check (a dialog id that doesn't exist): the text stays, without its click or hover. A `<` without `>` is text; closing a tag that isn't on does nothing; a tag left on runs to the end. To show a real tag as letters, give it as its own text_component: `styled("type ", text_component("<b>"), " for bold")`.
example:
  message{ player = me, text = styled("<gold><b>Shop</b></gold> <gray>open until <#5f5>8 pm") }
  message{ player = me, text = styled("<click run /spawn><hover text 'Back to <green>spawn'><u>Click here</u></hover></click>") }
  message{ player = me, text = styled("You found <hover item ", tostring(it), "><aqua>", it.id, "</aqua></hover>!") }
try: /lullaby run message{ player = me, text = styled("<gold>Hello <b>", me.name, "</b></gold>, <click suggest /lullaby run ><hover text '<green>Click me'><u>try a command</u></hover></click>") }
expert: Thread | main thread, like every script
expert: Cost | reading the tags is plain Lua, 1–2 µs per tag; then one call to vanilla's component codec, 10–100 µs; a hover item or entity costs what item_stack( ) or entity( ) costs (guess, not measured)
expert: Under the hood | plain Lua turns the tags into vanilla's codec shape ({ text = "", extra = { { text = "Shop", color = "gold", bold = true }, ... } }), which vanilla's component codec checks
expert: Can fail | an argument that isn't text, a number or a text_component (or table); a table argument vanilla's codec refuses. Never because of the tags
expert: Reload | the result is a plain table: it goes with the Lua state
expert: Time limit | checked: it calls into the game, so a script over script_time_limit stops here with the normal red error
status: unconfirmed
]]
function lib.styled(...)
	local segments, text, n = {}, {}, 0
	for i = 1, select("#", ...) do
		local x = (select(i, ...))
		local t = type(x)
		if t == "string" then
			n = n + 1; text[n] = x
		elseif t == "number" or I.is_int64(x) then
			n = n + 1; text[n] = I.to_text(x)
		elseif t == "table" and (meta_of(x) == nil or meta_of(x) == COMPONENT) then
			if n > 0 then segments[#segments + 1] = table.concat(text, "", 1, n); n = 0 end
			segments[#segments + 1] = x
		else
			-- FORMAT: wrong argument for styled()
			error("styled: argument " .. i .. " must be text, a number or a text_component, got " .. I.type_name(x), 2)
		end
	end
	if n > 0 then segments[#segments + 1] = table.concat(text, "", 1, n) end
	local parts = read_styled(segments)
	if #parts == 0 then return setmetatable({ text = "" }, COMPONENT) end
	local made = {}
	for i = 1, #parts do made[parts[i]] = true end
	for i = 1, #segments do if type(segments[i]) == "table" then made[segments[i]] = nil end end
	return checked(parts, made)
end

--[[doc
name: from_json( )
kind: reading
group: Items
words: json parse
syntax: from_json( text, "item_stack" )
lead: Reads vanilla's JSON as an item stack (for text: text_component{ raw = json }).
arg: text | text | The JSON.
arg: type_name | text | "item_stack".
returns: item_stack
expert: Thread | main thread, like every script
expert: Cost | 20–300 µs, more for big JSON (guess, not measured)
expert: Under the hood | vanilla's JSON reader and codec, as datapacks use them
expert: Can fail | bad JSON, a type other than item_stack, values vanilla refuses
expert: Reload | results go with the Lua state
expert: Time limit | checked: it calls into the game, so a script over script_time_limit stops here with the normal red error
status: unconfirmed
]]
function lib.from_json(text, type_name)
	-- FORMAT: wrong arguments for from_json()
	if type(text) ~= "string" then error("from_json needs JSON text, got " .. I.type_name(text), 2) end
	if type_name ~= "item_stack" then
		error("from_json: type must be \"item_stack\" (text: text_component{ raw = json }), got " .. tostring(type_name), 2)
	end
	return new_item(J.from_json(text, type_name))
end

-- ---------------------------------------------------------------------------------------------------------------
-- item_type: an item kind (vanilla's Item), one table per id, so == is free. Its parts come from Java as one wire
-- string on the first read (J.item_type_info) and are decoded again for each read, so every read is your own copy.
-- ---------------------------------------------------------------------------------------------------------------

local TYPE = { __metatable = false }
kind_by_meta[TYPE] = "item_type"
I.TYPE_META = TYPE
local types = {}                                      -- full id -> item_type (kept: there are only so many items)
local type_bytes = setmetatable({}, { __mode = "k" }) -- item_type -> its wire string, once read

local function type_info(t)
	local bytes = type_bytes[t]
	if not bytes then
		bytes = J.item_type_info(rawget(t, 1))
		type_bytes[t] = bytes
	end
	return buffer.decode(bytes)
end

local function type_has(info)
	local names = { "id", "components", "tags" }
	for _, name in ipairs(info.names) do names[#names + 1] = name end
	return table.concat(names, ", ")
end

TYPE.__index = function(t, key)
	if key == "id" then return rawget(t, 1) end
	local info = type_info(t)
	if key == "components" then return setmetatable(info.components, COMPONENTS) end
	if key == "tags" then return info.tags end
	local value = info.fields[key]
	if value ~= nil then
		for _, name in ipairs(info.texts) do
			if name == key then return setmetatable(value, COMPONENT) end
		end
		return value
	end
	for _, name in ipairs(info.names) do
		if name == key then return nil end -- a field this kind has, holding nothing
	end
	I.no_field("item_type", key, type_has(info), 2)
end
TYPE.__newindex = function(_, key)
	-- FORMAT: a script writes into an item_type
	error("item_type values can't be changed (." .. tostring(key) .. ")", 2)
end
TYPE.__tostring = function(t) return rawget(t, 1) end

--[[doc
name: item_type( )
kind: reading
group: Items
also: item_stack
words: item kind defaults block placer bucket
syntax: item_type( "stone" | item_stack | item_type )
lead: An item kind, like stone or diamond_sword: what every item of that kind is before its own changes. Its default components, its tags and the settings of its Java class that /give can't change (the block it places, the fluid of a bucket, the entity of a boat, what crafting leaves). Each kind exists once, so == works. Works wherever an item is taken: item_stack(item_type("stone")) is one stone.
arg: item | text · item_stack · item_type | An item id ("stone", "minecraft:stone"), or an item_stack (its kind).
returns: item_type
field: id | text | The full id, like "minecraft:stone".
field: components | components | Every default component, keys as vanilla writes them: t.components["minecraft:max_stack_size"] == 64 (short keys work too). Your own copy.
field: tags | list of text | Its item tags, like "minecraft:stone_tool_materials". Your own copy.
field: <field> | text · number · boolean · text_component · list | The settings of its Java class by Mojang's names in snake_case, only where vanilla's class has them: block (what it places: "minecraft:stone"), wall_block and attachment_direction (torches, signs, heads), content (a bucket's fluid), type or entity_type (the entity of mob buckets, minecarts, paintings, boats; vanilla names it differently per class), empty_sound, place_sound, can_interact_with and consume_item_damage (carrot on a stick), the texts and icons of smithing templates; every item has crafting_remaining_item (what crafting leaves, as item text; nil: nothing) and description_id (its translation key). Reading one this kind doesn't have is an error listing the ones it has.
method: tostring(t) | text | The id.
method: a == b | boolean | The same kind (each exists once).
expert: Thread | main thread, like every script
expert: Cost | the first read of a kind's parts asks Java once, 20–200 µs; then each read 2–20 µs (it decodes your copy) (guess, not measured)
expert: Under the hood | vanilla's item registry: the item's bound default components through vanilla's codecs, its holder's tags, and reflection over its class's final fields (nms/ItemFields.java)
expert: Can fail | unknown item id; text with components ("stone[damage=1]") is no id
expert: Reload | made new after reload
expert: Time limit | checked: it calls into the game, so a script over script_time_limit stops here with the normal red error
status: unconfirmed
]]
function lib.item_type(x)
	local meta = meta_of(x)
	if meta == TYPE then return x end
	local id
	if meta == ITEM then
		id = x.id
	elseif type(x) == "string" then
		id = J.item_type_id(x)
	else
		-- FORMAT: wrong argument for item_type()
		error("item_type needs an item id like \"stone\", an item_stack or an item_type, got " .. I.type_name(x), 2)
	end
	local t = types[id]
	if not t then
		t = setmetatable({ id }, TYPE)
		types[id] = t
	end
	return t
end

-- ---------------------------------------------------------------------------------------------------------------
-- register_item{ }: collected while scripts load, applied all at once at the end (nms/CustomItems.java)
-- ---------------------------------------------------------------------------------------------------------------

local debug_getinfo = debug.getinfo -- private copy: the sandbox removes debug from scripts' reach

--[[doc
name: register_item{ }
kind: doing
group: Registries
also: item_type
words: item kind block placer bucket change items
syntax: register_item{ id = text, <field> = value, ... }
lead: Changes an item kind: every item of it, on the whole server. So far vanilla items ("stone"), item tags ("#minecraft:boats") and every item ("*"), with the settings of their Java class that /give can't change. They are vanilla's own fields, really used by vanilla's code: register_item{ id = "stone", block = "dirt" } makes every stone item place dirt. Only while scripts load (at the top of a file). Each load first puts every changed item back to vanilla, so a removed line goes back too. item_type( ) reads every field back by the same name.
arg: id | text | A vanilla item ("stone"), "#tag" for every item in that item tag, or "*" for every item. A group sets each field on each of its items that has it; a single item's own register_item{ } wins over a group.
arg: <field>? | text · number · boolean · text_component · item_stack · item_type · list | Any field item_type( ) shows besides id, components and tags, by the same name: block (what it places), wall_block and attachment_direction (torches, signs, heads), content (a bucket's fluid), type or entity_type (the entity of mob buckets, minecarts, paintings, boats; only entities of the same sort: a boat takes boats), empty_sound, place_sound, can_interact_with, consume_item_damage, crafting_remaining_item (what crafting leaves: an item, or false for nothing), description_id. A field the item doesn't have is an error listing the ones it has.
returns: nothing
example:
  register_item{ id = "stone", block = "dirt" }                         -- stone places dirt
  register_item{ id = "water_bucket", content = "lava" }                -- the water bucket pours lava
  register_item{ id = "milk_bucket", crafting_remaining_item = false }  -- crafting with milk keeps no bucket
expert: Thread | main thread, like every script
expert: Cost | nothing per use: vanilla's own code reads the changed field. At load, about 1 µs per field and item (guess, not measured)
expert: Under the hood | writes vanilla's final fields of the Item object by reflection (nms/ItemFields.java), keeping the originals to put back at each load
expert: Can fail | unknown item, tag or field, a value of the wrong kind (a cow for a boat); new items (lullaby:...) can't be declared yet
expert: Reload | everything goes back to vanilla first, then this load's declarations apply; the players' games keep vanilla's own items, so what they predict is vanilla's until the server answers (a stone item with block = dirt shows stone for a moment, then dirt), and the smithing template texts and icons and description_id, which only the games show, show no change
expert: Time limit | checked: it calls into the game, so a script over script_time_limit stops here with the normal red error
status: unconfirmed
]]
function lib.register_item(a)
	-- FORMAT: register_item{} without { }, outside loading, without a text id
	if type(a) ~= "table" then error("register_item{} needs { }: register_item{ id = \"stone\", block = \"dirt\" }", 2) end
	if not I.loading then error("register_item{} works only while scripts load (at the top of a file)", 2) end
	if type(a.id) ~= "string" then
		error("register_item{}: id must be text like \"stone\", \"#minecraft:boats\" or \"*\", got " .. I.type_name(a.id), 2)
	end
	local fields, any = {}, false
	for key, value in raw_next, a do
		if key ~= "id" then fields[key] = value; any = true end
	end
	local info = debug_getinfo(2, "Sl")
	J.item_decl((a.id:gsub("[\t\n]", " ")), info.source:sub(2), tostring(info.currentline), any and I.wire(fields) or nil)
end

-- After all scripts loaded (loader.lua): Java applies the declarations; its problems become normal reports at their lines.
function I.items_declared()
	local problems = J.items_declare()
	for line in problems:gmatch("[^\n]+") do
		local kind, file, at, message = line:match("^([^\t]*)\t([^\t]*)\t([^\t]*)\t(.*)$")
		J.report(kind, file, tonumber(at) or -1, "register_item{}", message)
	end
end

-- ---------------------------------------------------------------------------------------------------------------
-- pairs and next (LuaJIT ignores __pairs, so Lullaby has its own; core.lua puts them into the sandbox)
-- ---------------------------------------------------------------------------------------------------------------

local function load_all(t)
	local meta = meta_of(t)
	if meta == ITEM then
		for part in raw_next, PARTS do local _ = t[part] end
	elseif meta == I.STATE_META or meta == I.TYPE_META then
		return false
	end
	return true
end

-- FORMAT: pairs/next given something that is not a table (the same words as Lua's own message)
local NOT_TABLE = "bad argument #1 to '%s' (table expected, got %s)"

function I.next(t, key)
	if type(t) ~= "table" then error(format(NOT_TABLE, "next", I.type_name(t)), 2) end
	if not load_all(t) then return nil end
	local k, v = raw_next(t, key)
	return k, v
end

local function nothing() return nil end
function I.pairs(t)
	if type(t) ~= "table" then error(format(NOT_TABLE, "pairs", I.type_name(t)), 2) end
	if not load_all(t) then return nothing, t, nil end
	return raw_next, t, nil
end
