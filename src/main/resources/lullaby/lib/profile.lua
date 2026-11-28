-- Lullaby library: measuring. /lullaby profile start|stop (Java: debug/Profiler.java owns the profile and its report)
-- turns this on and off; here are the script rows of the report:
--   script slices   tasks.lua times every run of a handler or task until it ends or waits (P.begin, P.finish)
--   measure{ }      a script times a piece of its own code (waits taken off)
--   tally{ }        a script counts something
-- While no profile runs, each of them costs one check of P.on.
--
-- Own time: a slice that starts another task (run{ } inside a handler) counts without that task's slice, which is
-- its own row; so the rows add up to the real time. What one measurement costs (two calls of J.nanos) is measured
-- when the profile starts and taken off every slice and measure{ }.
local J, lib, I = ...

local nanos = J.nanos
local type, error, tostring, pairs, select = type, error, tostring, pairs, select
local format, gsub, concat = string.format, string.gsub, table.concat

local P = { on = false, child = 0, overhead = 0, run = 0 }
I.profile = P

local slices, marks, tallies = {}, {}, {}

local function add(rows, key, own, total)
	local r = rows[key]
	if not r then
		r = { 0, 0, 0, 0 }
		rows[key] = r
	end
	r[1] = r[1] + 1
	r[2] = r[2] + own
	r[3] = r[3] + total
	if own > r[4] then r[4] = own end
end

-- The start of a timed piece: its start time and the time of timed pieces inside the one around it so far.
function P.begin()
	local outer = P.child
	P.child = 0
	return nanos(), outer
end

-- The end of a piece from P.begin. key_of(x) names its row, worked out only now (after the time is read).
-- Everything this costs counts for the piece around it as time of a timed piece, so it is taken off there too.
function P.finish(t0, outer, key_of, x)
	local t1 = nanos()
	local total = t1 - t0 - P.overhead
	if total < 0 then total = 0 end
	local own = total - P.child
	if own < 0 then own = 0 end
	add(slices, key_of(x), own, total)
	P.child = outer + (nanos() - t0)
end

-- Called by Java (Profiler.begin, and after a reload in the middle of a profile).
function I.profile_start()
	slices, marks, tallies = {}, {}, {}
	P.child = 0
	P.run = J.profile_run()
	-- what one measurement adds: the smallest gap between two readings
	local least = math.huge
	for _ = 1, 200 do
		local a = nanos()
		local b = nanos()
		if b - a < least then least = b - a end
	end
	P.overhead = least
	P.on = true
end

-- Called by Java at the stop and before a reload: the rows as text (format in Profiler.addLua), and the profile
-- ends here.
function I.profile_rows()
	if not P.on then return "" end
	P.on = false
	local out = { "overhead\t" .. format("%.0f", P.overhead) }
	local function rows(kind, list)
		for key, r in pairs(list) do
			out[#out + 1] = concat({ kind, (gsub(key, "[\t\n]", " ")), format("%.0f", r[1]), format("%.17g", r[2]),
				format("%.0f", r[3]), format("%.0f", r[4]) }, "\t")
		end
	end
	rows("slice", slices)
	rows("measure", marks)
	rows("tally", tallies)
	return concat(out, "\n")
end

-- ---------------------------------------------------------------------------------------------------------------
-- Public functions
-- ---------------------------------------------------------------------------------------------------------------

local function measured(name, t0, run, task, paused, ...)
	local t1 = nanos()
	if P.on and P.run == run then
		local total = t1 - t0 - P.overhead - ((task and task.paused or 0) - paused)
		if total < 0 then total = 0 end
		add(marks, name, total, total)
	end
	return ...
end

local MEASURE_TAKES = I.takes(2)
--[[doc
name: measure{ }
kind: doing
group: Measuring
words: profile time timing benchmark speed slow lag performance how long stopwatch
syntax: measure{ "name", function() ... end }
lead: Runs the function now and gives back what it returns. While /lullaby profile runs, its time is added to the row "name" of the report (runs, time in all, average, longest). Waits inside it are not counted, only the time it really ran.
arg: 1 | string | The row's name in the report; several places may use the same name.
arg: 2 | function | The code to time.
returns: what the function returns
example:
  on{ "PlayerJoinEvent", function(event)
    measure{ "join setup", function()
      give_starter_items(event.player)
    end }
  end }
note: Start a profile first: /lullaby profile start, then do what you want to measure, then /lullaby profile stop shows the report. Without a profile measure{ } only runs the function.
expert: Thread | main thread, like every script
expert: Cost | without a profile: one check (guess 0.1–0.5 µs, not measured); with one: two clock readings, about 0.3–1 µs (guess, not measured), taken off the result
expert: Under the hood | the clock is Java's System.nanoTime; waits: the time between a wait and the task's next run is taken off
expert: Can fail | no { }, a name that isn't text, no function, an unknown field; an error inside the function goes on as usual (that run isn't counted)
expert: Reload | a measure{ } still running when the scripts reload isn't counted; the profile itself goes on
expert: Time limit | not checked here; the function's own calls into the game are
status: unconfirmed
]]
function lib.measure(a)
	if type(a) ~= "table" then error("measure{} needs { }: measure{ \"name\", function() ... end }", 2) end
	local name, f = a[1], a[2]
	if type(name) ~= "string" then error("measure{}: the first value must be a name text, got " .. I.type_name(name), 2) end
	if type(f) ~= "function" then error("measure{}: the second value must be a function, got " .. I.type_name(f), 2) end
	I.only(a, "measure{}", MEASURE_TAKES, 2)
	if not P.on then return f() end
	local task = I.current_task()
	local paused = task and task.paused or 0
	local run = P.run
	return measured(name, nanos(), run, task, paused, f())
end

local TALLY_TAKES = I.takes(1, "amount")
--[[doc
name: tally{ }
kind: doing
group: Measuring
words: count counter how often how many statistics stats profile
syntax: tally{ "name", amount = number }
lead: Counts something while /lullaby profile runs: the report shows each name's sum, how much per second and how many calls. Without a profile it does nothing.
arg: 1 | string | The row's name in the report.
arg: amount? | number | What to add; 1 if not given.
returns: nothing
example:
  on{ "ProjectileLaunchEvent", function(event)
    tally{ "projectiles" }
  end }
  on{ "EntityDamageEvent", function(event)
    tally{ "damage dealt", amount = event.damage }
  end }
note: Start a profile first (/lullaby profile start), stop it to see the sums (/lullaby profile stop).
expert: Thread | main thread, like every script
expert: Cost | without a profile: one check; with one: one table update (guess 0.1–1 µs, not measured)
expert: Under the hood | plain Lua, kept until the profile stops
expert: Can fail | no { }, a name that isn't text, an amount that isn't a number, an unknown field
expert: Reload | the sums so far stay in the profile
expert: Time limit | not checked: it never calls into the game
status: unconfirmed
]]
function lib.tally(a)
	if type(a) ~= "table" then error("tally{} needs { }: tally{ \"name\" }", 2) end
	local name, amount = a[1], a.amount
	if type(name) ~= "string" then error("tally{}: the first value must be a name text, got " .. I.type_name(name), 2) end
	if amount == nil then
		amount = 1
	elseif type(amount) ~= "number" then
		error("tally{}: amount must be a number, got " .. I.type_name(amount), 2)
	end
	I.only(a, "tally{}", TALLY_TAKES, 2)
	if not P.on then return end
	local r = tallies[name]
	if not r then
		r = { 0, 0, 0, 0 }
		tallies[name] = r
	end
	r[1] = r[1] + 1
	r[2] = r[2] + amount
end
