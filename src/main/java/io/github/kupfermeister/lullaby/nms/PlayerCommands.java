package io.github.kupfermeister.lullaby.nms;

import com.mojang.brigadier.CommandDispatcher;
import io.github.kupfermeister.lullaby.lua.Wire;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.plugin.Plugin;

/**
 * player.shown_commands and player.allowed_commands (jft 2026-11-29), changed with modify_entity{ }: per player, the
 * commands their game is told about (chat suggestions, tab completion) and the commands they may run. Both are lists
 * of the commands' first words ("lobby", "minecraft:tp"), nil for every command (the default). Hiding is not
 * blocking: a hidden command still runs unless allowed_commands leaves it out.
 *
 * <p>Shown: Paper's PlayerCommandSendEvent, which vanilla's command packet passes through, drops the others; a change
 * sends the player vanilla's command tree again. Allowed: a command the player types whose first word isn't on the list
 * is cancelled before anything runs it and answered with vanilla's own reply to an unknown command (vanilla builds it:
 * the text is parsed against an empty dispatcher and handed to vanilla's command runner, so the wording, colors, the
 * "<--[HERE]" line and its click are exactly vanilla's). Kept for the plugin's lifetime (a reload keeps them), dropped
 * when the player quits. Main thread only.
 */
public final class PlayerCommands {

    private static final Map<UUID, Set<String>> SHOWN = new HashMap<>(), ALLOWED = new HashMap<>();

    private PlayerCommands() {
    }

    /** Once per plugin run (Lullaby.java). */
    public static void start(Plugin plugin) {
        plugin.getServer().getPluginManager().registerEvents(new Listener() {
            @EventHandler
            public void send(org.bukkit.event.player.PlayerCommandSendEvent e) {
                Set<String> shown = SHOWN.get(e.getPlayer().getUniqueId());
                if (shown != null) e.getCommands().removeIf(name -> !shown.contains(name));
            }

            @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
            public void run(org.bukkit.event.player.PlayerCommandPreprocessEvent e) {
                Set<String> allowed = ALLOWED.get(e.getPlayer().getUniqueId());
                if (allowed == null) return;
                String command = e.getMessage().startsWith("/") ? e.getMessage().substring(1) : e.getMessage();
                int space = command.indexOf(' ');
                if (allowed.contains(space < 0 ? command : command.substring(0, space))) return;
                e.setCancelled(true);
                ServerPlayer p = ((org.bukkit.craftbukkit.entity.CraftPlayer) e.getPlayer()).getHandle();
                CommandSourceStack source = p.createCommandSourceStack();
                // vanilla's reply to an unknown command: an empty dispatcher knows no command at all
                MinecraftServer.getServer().getCommands().performCommand(new CommandDispatcher<CommandSourceStack>().parse(command, source), command);
            }

            @EventHandler
            public void quit(org.bukkit.event.player.PlayerQuitEvent e) {
                SHOWN.remove(e.getPlayer().getUniqueId());
                ALLOWED.remove(e.getPlayer().getUniqueId());
            }
        }, plugin);
    }

    /** The field's value: a list of command words, or false for every command (null in Java). */
    static List<String> names(Fields a, String f) {
        Object v = a.raw(f);
        if (Boolean.FALSE.equals(v)) return null;
        List<String> out = new ArrayList<>();
        for (Object name : a.list(f)) {
            // FORMAT: a command name that is no word
            if (!(name instanceof String s) || s.isEmpty() || s.contains(" ") || s.startsWith("/")) {
                throw a.wrong(f, "a list of command words without / (\"lobby\") or false for all", name);
            }
            out.add(s);
        }
        return out;
    }

    static void setShown(ServerPlayer p, List<String> names) {
        if (names == null) SHOWN.remove(p.getUUID());
        else SHOWN.put(p.getUUID(), new LinkedHashSet<>(names));
        MinecraftServer.getServer().getCommands().sendCommands(p); // the game forgets the others at once
    }

    static void setAllowed(ServerPlayer p, List<String> names) {
        if (names == null) ALLOWED.remove(p.getUUID());
        else ALLOWED.put(p.getUUID(), new LinkedHashSet<>(names));
    }

    static Object shown(ServerPlayer p) {
        Set<String> s = SHOWN.get(p.getUUID());
        return s == null ? null : new Wire.Tree(new ArrayList<Object>(s));
    }

    static Object allowed(ServerPlayer p) {
        Set<String> s = ALLOWED.get(p.getUUID());
        return s == null ? null : new Wire.Tree(new ArrayList<Object>(s));
    }
}
