package io.github.kupfermeister.lullaby;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextColor;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.event.EventPriority;
import org.bukkit.event.player.PlayerJoinEvent;

/**
 * Built-in join message: every player who joins gets a short "this server runs Lullaby" note with a link to the repo.
 * Scripts can't change it. The only switch is the config key {@code hide_ad = true}, which jft (2026-11-29) wants
 * kept out of the docs, the default config and DEFAULTS in core.lua on purpose: whoever finds it may use it.
 */
public final class JoinAd {

    private static final String URL = "https://github.com/Kupfermeister/Lullaby";
    private static final TextColor PURPLE = TextColor.color(0x8340ff);
    private static final TextColor LIGHT_PURPLE = TextColor.color(0xa980ff);
    private static final TextColor YELLOW = TextColor.color(0xffd52d);

    private static final Component RULE = Component.text(" ".repeat(80), NamedTextColor.RED, TextDecoration.STRIKETHROUGH);
    private static final Component MESSAGE = Component.text()
            .append(RULE).appendNewline()
            .append(Component.text("This Server is Running", PURPLE))
            .append(Component.text(" Lullaby ☽", YELLOW)).appendNewline()
            .append(Component.text("Free Scripting Plugin ", LIGHT_PURPLE))
            .append(Component.text("github.com/Kupfermeister/Lullaby", LIGHT_PURPLE, TextDecoration.UNDERLINED)
                    .clickEvent(ClickEvent.openUrl(URL)))
            .appendNewline()
            .append(RULE)
            .build();

    // config hide_ad; set at every load (core.lua I.setup), read on the main thread
    private static volatile boolean hidden;

    private JoinAd() {
    }

    public static void configure(boolean hide) {
        hidden = hide;
    }

    static void start(Lullaby plugin) {
        plugin.getServer().getPluginManager().registerEvent(PlayerJoinEvent.class, new org.bukkit.event.Listener() { },
                EventPriority.MONITOR, (listener, e) -> {
                    if (!hidden && e instanceof PlayerJoinEvent join) join.getPlayer().sendMessage(MESSAGE);
                }, plugin);
    }
}
