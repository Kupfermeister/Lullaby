package io.github.kupfermeister.lullaby.debug;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAccumulator;
import java.util.concurrent.atomic.LongAdder;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;

/**
 * {@code /lullaby profile start [seconds]} and {@code stop}: how long each part of Lullaby and each script took while
 * the profile ran, written as a report (top rows in chat and console, everything in
 * {@code plugins/lullaby/profiles/<date>.txt}).
 *
 * <p>What is timed is not picked by hand; it is every place where something outside calls into Lullaby:
 * <ul>
 * <li>main thread: each part of Lullaby's per-tick job (Lullaby.java) and every call from Java into Lua
 *     (LuaRuntime.enterLua: events, commands, the task scheduler, saving data, ...). Own time: a call inside another
 *     (a script's teleport{ } firing an event) counts only for the inner one, so the main thread total is exact.</li>
 * <li>network threads: Lullaby's own work in each packet hook (CustomBlocks, BlockEngine, BreakSpeed, Input).</li>
 * <li>Lullaby's worker threads: block worker jobs, world file jobs, data file writes.</li>
 * <li>script code: every time a handler or task runs until it ends or waits, and every final (tasks.lua, through
 *     profile.lua); measure{ } and tally{ } from scripts (profile.lua).</li>
 * </ul>
 * Left out on purpose: LullaBlend's link threads and sound mosaicing's job threads (they mostly wait for the network or
 * work through one long job that shows its own progress) and the watchdog thread (it only compares two numbers).
 *
 * <p>While no profile runs, each timed place costs one check of a boolean. While one runs, Java adds about two
 * System.nanoTime() calls (some 25 ns each) per timed call; Lua's measuring cost is measured at the start and taken
 * off each script row (profile.lua). Main thread state: main thread only; entries: any thread.
 */
public final class Profiler {

    private Profiler() {
    }

    /** Where an entry runs; the report has one section per place. */
    public enum Where { MAIN, NETWORK, WORKER }

    /** One timed thing: how often, how long in all, its own time (without timed calls inside it), the longest one. */
    public static final class Entry {
        final String name;
        final Where where;
        final LongAdder calls = new LongAdder();
        final LongAdder own = new LongAdder();
        final LongAdder total = new LongAdder();
        final LongAccumulator max = new LongAccumulator(Math::max, 0);

        Entry(String name, Where where) {
            this.name = name;
            this.where = where;
        }

        void add(long ownNanos, long totalNanos) {
            calls.increment();
            own.add(ownNanos);
            total.add(totalNanos);
            max.accumulate(ownNanos);
        }

        void reset() {
            calls.reset();
            own.reset();
            total.reset();
            max.reset();
        }
    }

    /** What start() gives while no profile runs: stop() then does nothing. */
    public static final long OFF = Long.MIN_VALUE;

    private static final ConcurrentHashMap<String, Entry> ENTRIES = new ConcurrentHashMap<>();
    private static volatile boolean on;

    // main thread only
    private static long[] stack = new long[32];
    private static int depth;
    private static long child;
    private static long startedAt, stopAt, ticks, silentAtStart, runNumber;
    private static Runnable whenDue; // the automatic stop of start <seconds>
    private static final Map<String, double[]> LUA = new LinkedHashMap<>(); // "kind\tname" -> calls, own (a tally: its sum), total, max
    private static long luaOverhead;

    // ---- timing (any code) ----

    /** The entry of that name, made the first time (keep it in a static field for hot places). */
    public static Entry entry(String name, Where where) {
        return ENTRIES.computeIfAbsent(name, n -> new Entry(n, where));
    }

    public static boolean running() {
        return on;
    }

    /** Any thread: the start of a timed piece, or OFF. */
    public static long start() {
        return on ? System.nanoTime() : OFF;
    }

    /** Any thread: the end of a piece started with {@link #start}. */
    public static void stop(Entry e, long t0) {
        if (t0 == OFF) return;
        long d = System.nanoTime() - t0;
        e.add(d, d);
    }

    /** Main thread: the start of a piece whose own time is wanted; always end it with stopMain (in a finally). */
    public static long startMain() {
        if (!on) return OFF;
        if (depth == stack.length) stack = Arrays.copyOf(stack, depth * 2);
        stack[depth++] = child;
        child = 0;
        return System.nanoTime();
    }

    public static void stopMain(Entry e, long t0) {
        if (t0 == OFF) return;
        long total = System.nanoTime() - t0;
        finishMain(e, total);
    }

    /** stopMain with the entry by name, looked up after the time is read (so the lookup isn't in the time). */
    public static void stopMain(String name, long t0) {
        if (t0 == OFF) return;
        long total = System.nanoTime() - t0;
        finishMain(entry(name, Where.MAIN), total);
    }

    private static void finishMain(Entry e, long total) {
        long own = total - child;
        child = stack[--depth] + total;
        e.add(Math.max(0, own), total);
    }

    // ---- the profile (main thread) ----

    /** A number that changes with every start (profile.lua ignores a measure{ } that began in an earlier profile). */
    public static long runNumber() {
        return runNumber;
    }

    /** Starts a profile; false if one runs. seconds > 0: {@code due} runs when that time is over (the automatic stop). */
    public static boolean begin(double seconds, Runnable due) {
        if (on) return false;
        for (Entry e : ENTRIES.values()) e.reset();
        LUA.clear();
        luaOverhead = 0;
        ticks = 0;
        runNumber++;
        if (depth == 0) child = 0;
        startedAt = System.nanoTime();
        stopAt = seconds > 0 ? startedAt + (long) (seconds * 1e9) : 0;
        whenDue = seconds > 0 ? due : null;
        silentAtStart = SilentErrors.total();
        on = true;
        return true;
    }

    /** Once per tick (main thread): counts ticks and runs the automatic stop when due. */
    public static void tick() {
        if (!on) return;
        ticks++;
        if (stopAt != 0 && System.nanoTime() - stopAt >= 0) {
            Runnable due = whenDue;
            whenDue = null;
            stopAt = 0;
            if (due != null) due.run();
        }
    }

    /**
     * Adds the rows of one Lua state (I.profile_rows in profile.lua): at the stop, and before a reload throws the
     * state away, so a reload in the middle loses nothing. Lines: "overhead\tns", then "kind\tname\tcalls\town\ttotal\tmax".
     */
    public static void addLua(String rows) {
        if (rows == null) return;
        for (String line : rows.split("\n")) {
            String[] p = line.split("\t");
            if (p.length == 2 && p[0].equals("overhead")) {
                luaOverhead = Math.max(luaOverhead, (long) parse(p[1]));
                continue;
            }
            if (p.length != 6) continue;
            double[] v = LUA.computeIfAbsent(p[0] + "\t" + p[1], k -> new double[4]);
            v[0] += parse(p[2]);
            v[1] += parse(p[3]);
            v[2] += parse(p[4]);
            v[3] = Math.max(v[3], parse(p[5]));
        }
    }

    private static double parse(String s) {
        try {
            return Double.parseDouble(s);
        } catch (NumberFormatException e) {
            SilentErrors.drop(e);
            return 0;
        }
    }

    /** The finished report. */
    public record Report(List<Component> chat, List<Component> console, Path file, String fileProblem) {
    }

    /**
     * Ends the profile (the Lua rows must have been added just before) and writes the report into
     * {@code folder/<date>.txt}. Null if no profile ran.
     */
    public static Report end(Path folder) {
        if (!on) return null;
        on = false;
        whenDue = null;
        long nanos = System.nanoTime() - startedAt;
        double seconds = nanos / 1e9;
        long tickCount = Math.max(1, ticks);

        List<Row> main = new ArrayList<>(), network = new ArrayList<>(), worker = new ArrayList<>();
        for (Entry e : ENTRIES.values()) {
            long calls = e.calls.sum();
            if (calls == 0) continue;
            Row r = new Row(e.name, calls, e.own.sum(), e.total.sum(), e.max.get());
            (e.where == Where.MAIN ? main : e.where == Where.NETWORK ? network : worker).add(r);
        }
        List<Row> scripts = new ArrayList<>(), measures = new ArrayList<>();
        List<Tally> tallies = new ArrayList<>();
        for (Map.Entry<String, double[]> l : LUA.entrySet()) {
            String[] k = l.getKey().split("\t", 2);
            double[] v = l.getValue();
            Row r = new Row(k[1], (long) v[0], (long) v[1], (long) v[2], (long) v[3]);
            switch (k[0]) {
                case "slice" -> scripts.add(r);
                case "measure" -> measures.add(r);
                case "tally" -> tallies.add(new Tally(k[1], v[1], (long) v[0]));
                default -> { }
            }
        }
        Comparator<Row> byOwn = Comparator.comparingLong(Row::own).reversed();
        main.sort(byOwn);
        network.sort(byOwn);
        worker.sort(byOwn);
        scripts.sort(byOwn);
        measures.sort(byOwn);
        tallies.sort(Comparator.comparingDouble(Tally::sum).reversed());

        long mainOwn = main.stream().mapToLong(Row::own).sum();
        long scriptOwn = scripts.stream().mapToLong(Row::own).sum();
        long silent = SilentErrors.total() - silentAtStart;

        // FORMAT: the profile report (chat and console show the first rows of each part; the file has every row)
        List<Line> lines = new ArrayList<>();
        lines.add(new Line(Kind.HEAD, String.format(Locale.ROOT, "Profile of %.1f s (%d ticks, %.1f per second)",
                seconds, ticks, ticks / Math.max(seconds, 1e-9))));
        lines.add(new Line(Kind.HEAD, String.format(Locale.ROOT,
                "Lullaby on the main thread: %s per tick (%.1f%% of a tick's 50 ms); of that script code: %s per tick",
                ms(mainOwn / (double) tickCount), mainOwn / (double) tickCount / 500_000.0, ms(scriptOwn / (double) tickCount))));

        section(lines, "Scripts (own time: without the tasks a handler starts; ms per tick, runs, average, longest)", scripts, tickCount, true);
        section(lines, "Lullaby, main thread (own time; a Lua row includes the scripts it ran)", main, tickCount, true);
        section(lines, "Lullaby, network threads (no lag for the server: they run beside it)", network, tickCount, false);
        section(lines, "Lullaby, worker threads (no lag for the server: they run beside it)", worker, tickCount, false);
        section(lines, "measure{ } (waits not counted; in all, runs, average, longest)", measures, tickCount, false);
        if (!tallies.isEmpty()) {
            lines.add(new Line(Kind.SECTION, "tally{ } (sum, per second, calls)"));
            for (Tally t : tallies) {
                lines.add(new Line(Kind.ROW, String.format(Locale.ROOT, "  %s  %s  (%s per second, %d calls)",
                        t.name, number(t.sum), number(t.sum / Math.max(seconds, 1e-9)), t.calls)));
            }
        }
        if (silent > 0) {
            lines.add(new Line(Kind.NOTE, silent + (silent == 1 ? " silent error" : " silent errors")
                    + " came while the profile ran (/lullaby silent lists them)"));
        }
        lines.add(new Line(Kind.NOTE, String.format(Locale.ROOT,
                "Measuring itself took about %s per script run; it is already taken off the script rows", us(luaOverhead))));

        Path file = folder.resolve(LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss")) + ".txt");
        String problem = null;
        StringBuilder all = new StringBuilder();
        for (Line l : lines) all.append(l.text).append('\n');
        try {
            Files.createDirectories(folder);
            Files.writeString(file, all.toString(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            problem = e.getMessage();
        }

        return new Report(shortened(lines, false), shortened(lines, true), file, problem);
    }

    /**
     * The first rows of each part, colored. console: "u" for "µ", which Windows consoles may show as garbage (as
     * ErrorReporter does with its symbols).
     */
    private static List<Component> shortened(List<Line> lines, boolean console) {
        List<Component> out = new ArrayList<>();
        int inSection = 0;
        for (Line l : lines) {
            if (l.kind == Kind.SECTION) inSection = 0;
            if (l.kind == Kind.ROW && ++inSection > CHAT_ROWS) {
                if (inSection == CHAT_ROWS + 1) out.add(Component.text("  ...", NamedTextColor.GRAY));
                continue;
            }
            String text = console ? l.text.replace("µ", "u") : l.text;
            out.add(Component.text(text, switch (l.kind) {
                case HEAD -> NamedTextColor.GOLD;
                case SECTION -> NamedTextColor.YELLOW;
                case ROW, NOTE -> NamedTextColor.GRAY;
            }));
        }
        return out;
    }

    private static final int CHAT_ROWS = 6;

    private enum Kind { HEAD, SECTION, ROW, NOTE }

    private record Line(Kind kind, String text) {
    }

    private record Row(String name, long calls, long own, long total, long max) {
    }

    private record Tally(String name, double sum, long calls) {
    }

    private static void section(List<Line> lines, String title, List<Row> rows, long ticks, boolean perTick) {
        if (rows.isEmpty()) return;
        lines.add(new Line(Kind.SECTION, title));
        for (Row r : rows) {
            String amount = perTick ? ms(r.own / (double) ticks) + "/tick" : ms(r.own) + " in all";
            lines.add(new Line(Kind.ROW, String.format(Locale.ROOT, "  %s  %s  %d %s, avg %s, max %s", amount, r.name,
                    r.calls, r.calls == 1 ? "run" : "runs", us(r.own / (double) r.calls), us(r.max))));
        }
    }

    private static String ms(double nanos) {
        double ms = nanos / 1e6;
        return String.format(Locale.ROOT, ms >= 100 ? "%.0f ms" : ms >= 1 ? "%.2f ms" : "%.3f ms", ms);
    }

    private static String us(double nanos) {
        if (nanos >= 1e6) return ms(nanos);
        double us = nanos / 1e3;
        return String.format(Locale.ROOT, us >= 10 ? "%.0f µs" : "%.1f µs", us);
    }

    private static String number(double n) {
        return n == Math.rint(n) && Math.abs(n) < 1e15 ? Long.toString((long) n) : String.format(Locale.ROOT, "%.2f", n);
    }
}
