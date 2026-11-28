package io.github.kupfermeister.lullaby.debug;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.logger.slf4j.ComponentLogger;

/**
 * Errors Lullaby catches on purpose and drops: a connection that closed in between, a cache file that is simply built
 * again, a fallback in the text tags. Every such catch (Java) and every such pcall (Lua, through {@code I.silent} in
 * core.lua) reports here, so a silent error that keeps repeating can be found: {@code /lullaby silent} lists them
 * all, and the config's {@code show_silent_errors = true} also writes them into the console (the first one of each
 * place with its stack, then once a minute how many more came).
 *
 * <p>Which catches report here is not picked by hand: every catch in Lullaby's code that neither uses nor throws on
 * its exception does (a catch that throws a new error with a clear message is not silent). A new silent catch calls
 * {@link #drop} too.
 *
 * <p>A place is the catch's file and line (found from the stack only when an error happens, so a catch that never
 * fires costs nothing) plus the error's class. Any thread: Netty's, the workers' and the main thread all report here.
 */
public final class SilentErrors {

    private SilentErrors() {
    }

    /** One place: where it was caught and what was caught. */
    public static final class Group {
        final String where;
        final String what;
        final String firstMessage;
        final LongAdder count = new LongAdder();
        final AtomicLong last = new AtomicLong();
        final long first;
        long shown; // the count the last console line covered (main thread)

        Group(String where, String what, String message, long now) {
            this.where = where;
            this.what = what;
            this.firstMessage = message;
            this.first = now;
        }
    }

    private static final ConcurrentHashMap<String, Group> GROUPS = new ConcurrentHashMap<>();
    private static final LongAdder TOTAL = new LongAdder();
    private static final long MINUTE = 60_000_000_000L;
    private static volatile boolean show; // config show_silent_errors
    private static volatile ComponentLogger logger;
    private static long nextSummary; // main thread

    /** Config show_silent_errors; once per load. */
    public static void configure(ComponentLogger log, boolean showInConsole) {
        logger = log;
        show = showInConsole;
    }

    /** A Java catch drops {@code e}: call this inside the catch. */
    public static void drop(Throwable e) {
        String where = StackWalker.getInstance().walk(s -> s.skip(1).findFirst())
                .map(f -> f.getFileName() + ":" + f.getLineNumber()).orElse("?");
        record(where, e.getClass().getSimpleName(), e.getMessage(), e);
    }

    /** A Lua pcall in the library drops an error ({@code I.silent} in core.lua): place "lazy.lua:514". */
    public static void lua(String where, String message) {
        record(where, "Lua error", message, null);
    }

    private static void record(String where, String what, String message, Throwable e) {
        long now = System.nanoTime();
        TOTAL.increment();
        boolean[] fresh = {false};
        Group g = GROUPS.computeIfAbsent(where + " " + what, k -> {
            fresh[0] = true;
            return new Group(where, what, message == null ? "" : message, now);
        });
        g.count.increment();
        g.last.set(now);
        if (fresh[0] && show) {
            ComponentLogger log = logger;
            if (log == null) return;
            // FORMAT: the first silent error of a place (config show_silent_errors), console only, yellow
            StringBuilder text = new StringBuilder("Silent error at " + where + ": " + what);
            if (message != null && !message.isEmpty()) text.append(": ").append(message);
            if (e != null) {
                StackTraceElement[] stack = e.getStackTrace();
                for (int i = 0; i < Math.min(stack.length, 12); i++) text.append("\n  at ").append(stack[i]);
                if (stack.length > 12) text.append("\n  ... ").append(stack.length - 12).append(" more");
            }
            log.warn(Component.text(text.toString(), NamedTextColor.YELLOW));
            g.shown = 1;
        }
    }

    /** How many silent errors came since the server started (the profile report shows how many came while it ran). */
    public static long total() {
        return TOTAL.sum();
    }

    /** Once per tick, main thread: once a minute, how many more came at each place (only with show_silent_errors). */
    public static void tick() {
        if (!show || GROUPS.isEmpty()) return;
        long now = System.nanoTime();
        if (now - nextSummary < 0) return;
        nextSummary = now + MINUTE;
        ComponentLogger log = logger;
        if (log == null) return;
        for (Group g : GROUPS.values()) {
            long count = g.count.sum();
            if (count <= g.shown) continue;
            long more = count - g.shown;
            g.shown = count;
            if (more == count && count == 1) continue; // its first line was just shown
            // FORMAT: the minute summary of a silent error place, console only, yellow
            log.warn(Component.text("Silent error at " + g.where + ": " + g.what + " " + more
                    + (more == 1 ? " more time" : " more times") + " in the last minute (" + count + " in all)", NamedTextColor.YELLOW));
        }
    }

    /** Every place, most first (for /lullaby silent). */
    public static List<Group> groups() {
        List<Group> all = new ArrayList<>(GROUPS.values());
        all.sort(Comparator.comparingLong((Group g) -> g.count.sum()).reversed());
        return all;
    }

    public static void clear() {
        GROUPS.clear();
    }

    /** The lines of /lullaby silent. */
    public static List<Component> listing() {
        List<Group> all = groups();
        List<Component> out = new ArrayList<>();
        if (all.isEmpty()) {
            // FORMAT: /lullaby silent with nothing caught
            out.add(Component.text("No silent errors since the server started (or since /lullaby silent clear)", NamedTextColor.GREEN));
            return out;
        }
        long now = System.nanoTime();
        long sum = 0;
        for (Group g : all) sum += g.count.sum();
        // FORMAT: /lullaby silent: head, then one line per place (most first)
        out.add(Component.text(sum + " silent errors at " + all.size() + (all.size() == 1 ? " place" : " places")
                + (show ? "" : " (show_silent_errors = true in the config also writes them into the console)"), NamedTextColor.YELLOW));
        for (Group g : all) {
            String message = g.firstMessage.length() > 120 ? g.firstMessage.substring(0, 120) + "..." : g.firstMessage;
            out.add(Component.text("  " + g.count.sum() + "x  " + g.where + "  " + g.what
                    + "  last " + ago(now - g.last.get()) + " ago" + (message.isEmpty() ? "" : "  " + message), NamedTextColor.GRAY));
        }
        return out;
    }

    static String ago(long nanos) {
        long s = nanos / 1_000_000_000L;
        if (s < 60) return s + "s";
        if (s < 3600) return s / 60 + "m";
        if (s < 86400) return s / 3600 + "h";
        return s / 86400 + "d";
    }
}
