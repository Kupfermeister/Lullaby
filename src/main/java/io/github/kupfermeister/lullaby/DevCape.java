package io.github.kupfermeister.lullaby;

import com.destroystokyo.paper.profile.PlayerProfile;
import com.destroystokyo.paper.profile.ProfileProperty;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import io.github.kupfermeister.lullaby.debug.SilentErrors;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.UUID;
import org.bukkit.event.EventPriority;
import org.bukkit.event.player.AsyncPlayerPreLoginEvent;

/**
 * Author cape (jft 2026-11-29): the Lullaby author's account (by UUID, so a look-alike name on an offline server
 * never gets it) logs in wearing this cape, as if it were the account's own cape.
 *
 * <p>Weak on purpose: it is put into the login profile at the earliest step (pre-login), at the lowest priority, and
 * registered first thing in onEnable. Every other plugin that sets skins or capes (at pre-login or later, e.g. a
 * skin plugin on join) runs after it and simply replaces it. The account's skin stays as it is; only CAPE is set.
 * The changed texture has no Mojang signature anymore (the game doesn't need one, see nms/Textures.java).
 */
final class DevCape {

    private static final UUID OWNER = UUID.fromString("7e579af2-267d-498b-bacf-d3db18938d32");
    private static final String CAPE = "http://textures.minecraft.net/texture/cc8a23c0a1d7a1785601f106eb90e670e4b9d17418053bddd0b6a62e6f9c5f74";

    private DevCape() {
    }

    static void start(Lullaby plugin) {
        plugin.getServer().getPluginManager().registerEvent(AsyncPlayerPreLoginEvent.class, new org.bukkit.event.Listener() { },
                EventPriority.LOWEST, (listener, e) -> {
                    if (!(e instanceof AsyncPlayerPreLoginEvent pre) || !OWNER.equals(pre.getUniqueId())) return;
                    try {
                        PlayerProfile profile = pre.getPlayerProfile();
                        profile.setProperty(new ProfileProperty("textures", withCape(profile)));
                        pre.setPlayerProfile(profile);
                    } catch (RuntimeException ex) {
                        SilentErrors.drop(ex); // never stands in the way of logging in
                    }
                }, plugin);
    }

    /** The profile's textures (skin kept) with CAPE set, as base64. */
    private static String withCape(PlayerProfile profile) {
        JsonObject whole = null;
        for (ProfileProperty p : profile.getProperties()) {
            if (!p.getName().equals("textures")) continue;
            JsonElement e = JsonParser.parseString(new String(Base64.getDecoder().decode(p.getValue()), StandardCharsets.UTF_8));
            if (e.isJsonObject()) whole = e.getAsJsonObject();
        }
        if (whole == null) whole = new JsonObject();
        JsonObject textures;
        if (whole.get("textures") instanceof JsonObject t) {
            textures = t;
        } else {
            textures = new JsonObject();
            whole.add("textures", textures);
        }
        JsonObject cape = new JsonObject();
        cape.addProperty("url", CAPE);
        textures.add("CAPE", cape);
        return Base64.getEncoder().encodeToString(whole.toString().getBytes(StandardCharsets.UTF_8));
    }
}
