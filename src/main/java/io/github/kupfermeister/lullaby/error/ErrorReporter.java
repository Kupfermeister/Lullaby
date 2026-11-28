package io.github.kupfermeister.lullaby.error;

import io.github.kupfermeister.lullaby.nms.Nms;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.logger.slf4j.ComponentLogger;

/**
 * Shows script errors and warnings to every online op in chat and in the console. Chat:
 * <pre>
 * ⚠ Error in scripts/lobby/join.lua on line 12                      red (a warning: yellow, "Warning")
 *   via PlayerJoinEvent (on) → greet                                gray
 *   the Lua error message                                           gray
 *   37 times in 10s                                                 gray, only in a repeat summary
 * </pre>
 * The console gets the same lines without symbols ("->" instead of "→", no "⚠"), because many consoles (Windows'
 * default code page) show them as garbage like "ÔÜá", and all of it red (a warning: all yellow). The head names no
 * function: the via line already ends with it. A message may mark a part with vanilla color codes ("§b...§r"), shown
 * in that color in chat and console.
 * The same error (kind, file, line, message) repeating within the window is only counted; when the window ends, one
 * summary with the count is shown. The Lua library finds file, line, function and "via" (see core.lua); this class
 * only formats and sends. Main thread only.
 */
public final class ErrorReporter {

    private record Key(String kind, String file, int line, String message) {
    }

    private static final class Window {
        final long until;
        final String via;
        int repeats;

        Window(long until, String via) {
            this.until = until;
            this.via = via;
        }
    }

    private final ComponentLogger logger;
    private final Map<Key, Window> windows = new LinkedHashMap<>();
    private long windowNanos = 10_000_000_000L;
    private int errors; // errors since the last resetCount (shown in the reload summary)

    public ErrorReporter(ComponentLogger logger) {
        this.logger = logger;
    }

    public void setWindowSeconds(double seconds) {
        windowNanos = (long) (Math.max(0, seconds) * 1e9);
    }

    public void resetCount() {
        errors = 0;
    }

    public int count() {
        return errors;
    }

    /** kind: "error" or "warning"; file "" and line -1 when unknown; via may be "". */
    public void report(String kind, String file, int line, String via, String message) {
        if (kind.equals("error")) errors++;
        Key key = new Key(kind, file, line, message);
        long now = System.nanoTime();
        Window window = windows.get(key);
        if (window != null && now < window.until) {
            window.repeats++;
            return;
        }
        show(key, via, 0);
        windows.put(key, new Window(now + windowNanos, via));
    }

    /** Called every tick: shows the summary of each window that ended with repeats. */
    public void tick() {
        if (windows.isEmpty()) return;
        long now = System.nanoTime();
        Iterator<Map.Entry<Key, Window>> it = windows.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<Key, Window> entry = it.next();
            Window window = entry.getValue();
            if (now < window.until) continue;
            if (window.repeats > 0) show(entry.getKey(), window.via, window.repeats);
            it.remove();
        }
    }

    private void show(Key key, String via, int repeats) {
        boolean warning = key.kind().equals("warning");
        // FORMAT: script error and warning format; console without symbols, see the class comment.
        StringBuilder head = new StringBuilder(warning ? "Warning" : "Error");
        if (!key.file().isEmpty()) {
            head.append(" in ").append(key.file());
            if (key.line() > 0) head.append(" on line ").append(key.line());
        }
        StringBuilder details = new StringBuilder();
        if (!via.isEmpty()) details.append("\n  via ").append(via);
        details.append("\n  ").append(key.message());
        if (repeats > 0) details.append("\n  ").append(repeats).append(repeats == 1 ? " time in " : " times in ").append(Math.round(windowNanos / 1e9)).append('s');

        NamedTextColor color = warning ? NamedTextColor.YELLOW : NamedTextColor.RED;
        Nms.sendToOps(Component.text("⚠ " + head, color).append(colored(details.toString(), NamedTextColor.GRAY)));

        Component console = Component.text(head.toString(), color).append(colored(details.toString().replace("→", "->"), color));
        if (warning) logger.warn(console);
        else logger.error(console);
    }

    /**
     * A message with vanilla's color codes in it ("§b" aqua up to "§r", as Lullaby's own messages mark the part to see
     * first, like "custom_hardness is off"): each part in its code's color, the rest in {@code base}.
     */
    private static Component colored(String text, NamedTextColor base) {
        if (text.indexOf('§') < 0) return Component.text(text, base);
        Component out = Component.empty();
        NamedTextColor now = base;
        int from = 0;
        for (int i = text.indexOf('§'); i >= 0 && i + 1 < text.length(); i = text.indexOf('§', from)) {
            if (i > from) out = out.append(Component.text(text.substring(from, i), now));
            net.minecraft.ChatFormatting f = net.minecraft.ChatFormatting.getByCode(text.charAt(i + 1));
            if (f == net.minecraft.ChatFormatting.RESET) now = base;
            else if (f != null && NamedTextColor.NAMES.value(f.name().toLowerCase(java.util.Locale.ROOT)) != null) now = NamedTextColor.NAMES.value(f.name().toLowerCase(java.util.Locale.ROOT));
            from = i + 2;
        }
        if (from < text.length()) out = out.append(Component.text(text.substring(from), now));
        return out;
    }
}
