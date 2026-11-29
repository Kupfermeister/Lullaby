package io.github.kupfermeister.lullaby;

import io.github.kupfermeister.lullaby.debug.Profiler;
import io.github.kupfermeister.lullaby.lullablend.LullaBlend;
import io.github.kupfermeister.lullaby.nms.BlockEngine;
import io.github.kupfermeister.lullaby.nms.Nms;
import io.papermc.paper.plugin.lifecycle.event.types.LifecycleEvents;
import java.io.IOException;
import java.util.List;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.plugin.java.JavaPlugin;

/**
 * Plugin entry point. Paper creates this class (named in paper-plugin.yml) and calls onEnable/onDisable on the main
 * thread. Without scripts Lullaby changes nothing in the game: it only listens to events scripts use.
 */
public final class Lullaby extends JavaPlugin {

    // The per-tick job is added to vanilla's list once per server run and can't be removed, so it reads this field.
    private static volatile Engine tickTarget;
    private static boolean tickRegistered;
    private static volatile boolean blocksOn; // the block engine and LullaBlend run (false after the plugin stops)

    private Engine engine;

    // the per-tick job's parts in the profile report (debug/Profiler.java)
    private static final Profiler.Entry TICK_LULLABLEND = Profiler.entry("tick: LullaBlend", Profiler.Where.MAIN);
    private static final Profiler.Entry TICK_BLOCKS = Profiler.entry("tick: block engine (writing, fake blocks)", Profiler.Where.MAIN);
    private static final Profiler.Entry TICK_MINING = Profiler.entry("tick: server-side mining", Profiler.Where.MAIN);

    Engine engine() {
        return engine;
    }

    private boolean versionOk() {
        return stripZeros(getPluginMeta().getAPIVersion()).equals(stripZeros(Nms.minecraftVersion()));
    }

    /**
     * Plugin load, before any world exists: custom blocks are registered here (vanilla's block list only takes them
     * before the worlds load), from the ledger plugins/lullaby/blocks.txt that register_block{ } writes.
     */
    @Override
    public void onLoad() {
        if (!versionOk()) return; // onEnable says why
        try {
            io.github.kupfermeister.lullaby.nms.CustomBlocks.loadLedger(getDataPath(), getSLF4JLogger());
        } catch (RuntimeException e) {
            getSLF4JLogger().error("Lullaby could not register its new blocks; there are none this run", e); // FORMAT
        }
        // every mannequin from now on is Lullaby's own (register_entity{ } brains), before any world loads one
        io.github.kupfermeister.lullaby.nms.EntityKinds.install();
    }

    /**
     * Lullaby turns on before the worlds load (load: STARTUP in paper-plugin.yml), so each world gets Lullaby's chunk
     * codec for custom blocks before it reads a chunk. Everything else (scripts, block engine, LullaBlend) starts
     * once the server has loaded all worlds ({@link #startAfterWorlds}), as it did before.
     */
    @Override
    public void onEnable() {
        // Version lock: Lullaby uses Minecraft's own code (NMS), which changes between versions,
        // so it only runs on the exact Minecraft version it was built for. `api-version` in paper-plugin.yml is
        // filled from `minecraftVersion` in gradle.properties at build time.
        // Paper writes "26.3" as "26.3.0", Minecraft as "26.3": trailing ".0" parts are dropped before comparing.
        String builtFor = stripZeros(getPluginMeta().getAPIVersion());
        String running = stripZeros(Nms.minecraftVersion());
        if (!versionOk()) {
            // FORMAT: version lock error.
            // Console only, so no ⚠ (consoles often can't show it, see ErrorReporter). Paper's component logger
            // colors it in the console; logs/latest.log stays plain.
            getComponentLogger().error(Component.text("Lullaby " + getPluginMeta().getVersion()
                    + " needs Minecraft " + builtFor + ", but this server runs " + running
                    + ". Lullaby stays off. Use the Lullaby build for " + running + ".", NamedTextColor.RED));
            getServer().getPluginManager().disablePlugin(this);
            return;
        }

        DevCape.start(this); // first, so every other cape/skin change overrides it (DevCape.java)
        io.github.kupfermeister.lullaby.nms.CustomBlocks.start(this, getDataPath());
        io.github.kupfermeister.lullaby.nms.EntityKinds.start(this); // mobs of a register_entity{ } kind, as they enter a world
        getLifecycleManager().registerEventHandler(LifecycleEvents.COMMANDS, event -> {
            event.registrar().register(LullabyCommand.build(this), "Lullaby: reload the scripts, show the version or the saved data", List.of());
            event.registrar().register(LullabyCommand.buildShort(this), "Lullaby: reload the scripts", List.of());
        });
        if (!getServer().getWorlds().isEmpty()) {
            startAfterWorlds(); // turned on later than the server start (worlds exist already)
            return;
        }
        getServer().getPluginManager().registerEvent(org.bukkit.event.server.ServerLoadEvent.class, new org.bukkit.event.Listener() { },
                org.bukkit.event.EventPriority.LOWEST, (listener, e) -> {
                    if (engine == null) startAfterWorlds();
                }, this);
    }

    private void startAfterWorlds() {
        io.github.kupfermeister.lullaby.nms.CustomBlocks.serverLoaded();
        // The block engine and LullaBlend live as long as the plugin (a reload doesn't touch them); started before the
        // scripts load, because the config (read by the library) sets their limits and LullaBlend's port.
        BlockEngine.start(this);
        LullaBlend.start(this);
        io.github.kupfermeister.lullaby.nms.PlayerCommands.start(this); // shown_commands, allowed_commands
        JoinAd.start(this); // built-in join message (JoinAd.java)
        getServer().getPluginManager().registerEvents(new org.bukkit.event.Listener() {
            @org.bukkit.event.EventHandler
            public void join(org.bukkit.event.player.PlayerJoinEvent e) {
                BlockEngine.joined(e.getPlayer().getUniqueId());
            }
        }, this);

        engine = new Engine(this);
        try {
            engine.createDefaults();
        } catch (IOException e) {
            getSLF4JLogger().error("Lullaby could not create its files in {}", getDataPath(), e); // FORMAT
        }
        Engine.LoadResult started = engine.load();
        // One console line per start, so "no scripts were found" (a folder uploaded to the wrong place, plugins/lullaby
        // instead of plugins/Lullaby on Linux) can't pass unnoticed. Same words as the /lullaby reload summary.
        // FORMAT: start summary
        String summary = "Loaded " + started.scripts() + (started.scripts() == 1 ? " script" : " scripts") + " in "
                + started.millis() + " ms" + (started.errors() > 0 ? " with " + started.errors()
                + (started.errors() == 1 ? " error" : " errors") : "")
                + (started.scripts() == 0 ? " (none found in " + getDataPath().resolve("scripts") + ")" : "");
        getComponentLogger().info(Component.text(summary, started.errors() > 0 || started.scripts() == 0
                ? NamedTextColor.RED : NamedTextColor.GREEN));
        // The load event at start: plugins turn on before the server is ready, so it waits for the first tick (the
        // scheduler runs it then, as the console says "Done"; Paper drops it if the plugin stops before that tick).
        getServer().getScheduler().runTask(this, () -> engine.afterLoad(started, "start", null));

        tickTarget = engine;
        blocksOn = true;
        if (!tickRegistered) {
            tickRegistered = true;
            Nms.addTickable(() -> {
                if (blocksOn) {
                    long t = Profiler.startMain();
                    try {
                        LullaBlend.tick();
                    } finally {
                        Profiler.stopMain(TICK_LULLABLEND, t);
                    }
                    t = Profiler.startMain();
                    try {
                        BlockEngine.tick();
                    } finally {
                        Profiler.stopMain(TICK_BLOCKS, t);
                    }
                    t = Profiler.startMain();
                    try {
                        io.github.kupfermeister.lullaby.nms.BreakSpeed.tick();
                    } finally {
                        Profiler.stopMain(TICK_MINING, t);
                    }
                }
                Engine target = tickTarget;
                if (target != null) target.tick();
            });
        }
    }

    @Override
    public void onDisable() {
        tickTarget = null;
        blocksOn = false;
        LullaBlend.stop();
        BlockEngine.stop();
        io.github.kupfermeister.lullaby.nms.BreakSpeed.stop();
        if (engine != null) {
            engine.unload(false); // finals of running tasks run here, then server.data, w.data and c.data are saved
            engine.closeData();
            engine.worlds().close();
            engine.watchdog().shutdown();
        }
    }

    private static String stripZeros(String version) {
        while (version.endsWith(".0")) version = version.substring(0, version.length() - 2);
        return version;
    }
}
