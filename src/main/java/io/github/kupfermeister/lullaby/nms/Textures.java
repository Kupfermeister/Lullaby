package io.github.kupfermeister.lullaby.nms;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import io.github.kupfermeister.lullaby.debug.SilentErrors;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.IntFunction;
import java.util.regex.Pattern;
import net.minecraft.core.UUIDUtil;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.component.ResolvableProfile;

/**
 * The texture type (jft 2026-11-29) and profile values (the mannequin's profile, player heads).
 *
 * <p>A texture is Mojang's "textures" profile property: base64 of a JSON object like
 * {@code {"profileName":"x","textures":{"SKIN":{"url":"http://textures.minecraft.net/texture/<hash>",
 * "metadata":{"model":"slim"}},"CAPE":{"url":...}}}}. Lua keeps the base64 text; its table form is the same JSON with
 * the keys in small letters with underscores (profileName: profile_name, SKIN: skin). No signature is made or needed
 * (jft: not for players either). Any skin texture works as a cape (jft tested it).
 *
 * <p>A texture link can be given as the full link, the link without http(s)://, "texture/<hash>", the hash alone, or
 * base64 text of a whole texture (its skin link is taken). Links outside textures.minecraft.net and textures that
 * don't exist only WARN (jft 2026-11-29), never error: the game simply shows no skin then.
 *
 * <p>Existence check: one HEAD request per hash to https://textures.minecraft.net/texture/<hash> (built from the hash
 * alone: no request ever goes to a host a script names), on one background thread, each hash once per server run. At
 * most {@link #QUEUE} checks wait at a time; more are skipped (not checked, no warning).
 */
public final class Textures {

    private static final String HOST = "textures.minecraft.net";
    private static final Pattern HASH = Pattern.compile("[0-9a-fA-F]{16,128}");
    private static final Pattern NAME = Pattern.compile("[A-Za-z0-9_]{1,16}");
    private static final Pattern UUID_TEXT = Pattern.compile("[0-9a-fA-F]{8}-?[0-9a-fA-F]{4}-?[0-9a-fA-F]{4}-?[0-9a-fA-F]{4}-?[0-9a-fA-F]{12}");
    /** Hand-picked limit (named in the report): how many existence checks may wait at once. */
    private static final int QUEUE = 100;

    private static final Map<String, Boolean> EXISTS = new ConcurrentHashMap<>();
    private static final AtomicInteger WAITING = new AtomicInteger();
    private static ExecutorService checker;
    private static HttpClient http;

    private Textures() {
    }

    // ---- links ----

    /** A texture link from any of its short forms: the link as the game takes it. */
    static String link(String text, String field) {
        String s = text.trim();
        if (HASH.matcher(s).matches()) return "http://" + HOST + "/texture/" + s.toLowerCase(Locale.ROOT);
        if (s.startsWith("texture/")) return "http://" + HOST + "/" + s;
        if (s.startsWith("http://") || s.startsWith("https://")) return s;
        JsonObject whole = decodeOrNull(s); // before the "/" rule: base64 text can hold "/"
        if (whole != null) {
            String skin = skinLink(whole);
            if (skin != null) return skin;
        }
        if (s.contains("/")) return "http://" + s;
        // FORMAT: a texture link in no form Lullaby knows
        throw new IllegalArgumentException(field + " must be a texture link, \"texture/<hash>\", the hash or base64 texture text, got \"" + text + "\"");
    }

    private static String skinLink(JsonObject whole) {
        JsonElement t = whole.get("textures");
        if (t == null || !t.isJsonObject()) return null;
        JsonElement skin = t.getAsJsonObject().get("SKIN");
        if (skin == null || !skin.isJsonObject() || !skin.getAsJsonObject().has("url")) return null;
        return skin.getAsJsonObject().get("url").getAsString();
    }

    private static JsonObject decodeOrNull(String base64) {
        try {
            JsonElement e = JsonParser.parseString(new String(Base64.getDecoder().decode(base64.trim()), StandardCharsets.UTF_8));
            return e.isJsonObject() ? e.getAsJsonObject() : null;
        } catch (RuntimeException e) {
            SilentErrors.drop(e); // not base64 JSON: the caller says what it needs
            return null;
        }
    }

    private static String encode(JsonObject json) {
        return Base64.getEncoder().encodeToString(json.toString().getBytes(StandardCharsets.UTF_8));
    }

    /** Base64 text as it is, if it holds a texture JSON object; otherwise an error naming the field. */
    static String checkedBase64(String text, String field) {
        JsonObject whole = decodeOrNull(text);
        // FORMAT: base64 texture text that isn't one
        if (whole == null || !whole.has("textures")) throw new IllegalArgumentException(field + " must be base64 texture text, got \"" + text + "\"");
        return text.trim();
    }

    // ---- making and reading a texture ----

    /** texture(skin, cape): base64. skin may be null (a cape alone); each takes every link form or base64. */
    public static String make(String skin, String cape) {
        if (skin != null && cape == null && decodeOrNull(skin) instanceof JsonObject j && j.has("textures")) return skin.trim();
        JsonObject textures = new JsonObject();
        if (skin != null) textures.add("SKIN", url(link(skin, "texture: skin")));
        if (cape != null) textures.add("CAPE", url(link(cape, "texture: cape")));
        JsonObject whole = new JsonObject();
        whole.add("textures", textures);
        return encode(whole);
    }

    private static JsonObject url(String link) {
        JsonObject o = new JsonObject();
        o.addProperty("url", link);
        return o;
    }

    /** "profile_name" -> "profileName". */
    private static String camel(String snake) {
        StringBuilder out = new StringBuilder();
        boolean up = false;
        for (char c : snake.toCharArray()) {
            if (c == '_') up = true;
            else {
                out.append(up ? Character.toUpperCase(c) : c);
                up = false;
            }
        }
        return out.toString();
    }

    /** "profileName" -> "profile_name". */
    private static String snake(String camel) {
        StringBuilder out = new StringBuilder();
        for (char c : camel.toCharArray()) {
            if (Character.isUpperCase(c)) out.append('_').append(Character.toLowerCase(c));
            else out.append(c);
        }
        return out.toString();
    }

    /**
     * texture{ ... }: the table form (Codecs.plain tree) to base64. Keys: Mojang's in small letters with underscores;
     * under textures the texture sorts (skin, cape, elytra) in small letters, each { url = any link form, metadata = }.
     */
    public static String fromTable(Object tree) {
        if (!(tree instanceof Map<?, ?> map)) throw new IllegalArgumentException("texture{ } needs a table like { textures = { skin = { url = ... } } }");
        JsonObject whole = new JsonObject();
        for (Map.Entry<?, ?> e : map.entrySet()) {
            String key = String.valueOf(e.getKey());
            if (key.equals("textures")) {
                // FORMAT: texture{ } textures that is no table
                if (!(e.getValue() instanceof Map<?, ?> sorts)) throw new IllegalArgumentException("texture{ }: textures must be a table like { skin = { url = ... } }");
                JsonObject t = new JsonObject();
                for (Map.Entry<?, ?> s : sorts.entrySet()) {
                    String sort = String.valueOf(s.getKey());
                    JsonElement one = json(s.getValue(), "texture{ }: textures." + sort);
                    if (one.isJsonObject() && one.getAsJsonObject().has("url")) {
                        String u = one.getAsJsonObject().get("url").getAsString();
                        one.getAsJsonObject().addProperty("url", link(u, "texture{ }: textures." + sort + ".url"));
                    }
                    t.add(sort.toUpperCase(Locale.ROOT), one);
                }
                whole.add("textures", t);
            } else {
                whole.add(camel(key), json(e.getValue(), "texture{ }: " + key));
            }
        }
        return encode(whole);
    }

    private static JsonElement json(Object v, String field) {
        if (v instanceof Map<?, ?> m) {
            JsonObject o = new JsonObject();
            for (Map.Entry<?, ?> e : m.entrySet()) o.add(String.valueOf(e.getKey()), json(e.getValue(), field + "." + e.getKey()));
            return o;
        }
        if (v instanceof List<?> l) {
            com.google.gson.JsonArray a = new com.google.gson.JsonArray();
            for (Object item : l) a.add(json(item, field));
            return a;
        }
        if (v instanceof String s) return new com.google.gson.JsonPrimitive(s);
        if (v instanceof Boolean b) return new com.google.gson.JsonPrimitive(b);
        if (v instanceof Number n) {
            double d = n.doubleValue();
            return d == Math.floor(d) && Math.abs(d) < 1e15 ? new com.google.gson.JsonPrimitive((long) d) : new com.google.gson.JsonPrimitive(d);
        }
        // FORMAT: a value that can't go into a texture
        throw new IllegalArgumentException(field + " must be text, a number, true/false or a table, got " + Codecs.describe(v));
    }

    /** The table form of base64 texture text (texture.<field> reads it). */
    public static Map<Object, Object> toTable(String base64) {
        JsonObject whole = decodeOrNull(base64);
        if (whole == null) throw new IllegalArgumentException("not a texture: " + base64); // FORMAT: broken texture text
        Map<Object, Object> out = new LinkedHashMap<>();
        for (Map.Entry<String, JsonElement> e : whole.entrySet()) {
            if (e.getKey().equals("textures") && e.getValue().isJsonObject()) {
                Map<Object, Object> t = new LinkedHashMap<>();
                for (Map.Entry<String, JsonElement> s : e.getValue().getAsJsonObject().entrySet()) {
                    t.put(s.getKey().toLowerCase(Locale.ROOT), lua(s.getValue()));
                }
                out.put("textures", t);
            } else {
                out.put(snake(e.getKey()), lua(e.getValue()));
            }
        }
        return out;
    }

    private static Object lua(JsonElement e) {
        if (e.isJsonObject()) {
            Map<Object, Object> m = new LinkedHashMap<>();
            for (Map.Entry<String, JsonElement> x : e.getAsJsonObject().entrySet()) m.put(x.getKey(), lua(x.getValue()));
            return m;
        }
        if (e.isJsonArray()) {
            List<Object> l = new ArrayList<>();
            for (JsonElement x : e.getAsJsonArray()) l.add(lua(x));
            return l;
        }
        if (e.isJsonNull()) return LuaOps.NONE;
        var p = e.getAsJsonPrimitive();
        if (p.isBoolean()) return p.getAsBoolean();
        if (p.isNumber()) return p.getAsDouble();
        return p.getAsString();
    }

    // ---- warnings ----

    /**
     * The warnings for a texture right away (links the game won't load: not on textures.minecraft.net), and starts
     * the existence check of each Mojang link; {@code later} gets the warning of a texture that doesn't exist (on the
     * main thread).
     */
    public static List<String> check(String base64, Consumer<String> later) {
        List<String> now = new ArrayList<>();
        JsonObject whole = decodeOrNull(base64);
        if (whole == null || !(whole.get("textures") instanceof JsonObject t)) return now;
        for (Map.Entry<String, JsonElement> s : t.entrySet()) {
            if (!s.getValue().isJsonObject() || !s.getValue().getAsJsonObject().has("url")) continue;
            String u = s.getValue().getAsJsonObject().get("url").getAsString();
            String sort = s.getKey().toLowerCase(Locale.ROOT);
            URI uri;
            try {
                uri = URI.create(u);
            } catch (IllegalArgumentException e) {
                SilentErrors.drop(e);
                now.add("texture " + sort + ": \"" + u + "\" is no link; the game shows no " + sort + " for it"); // FORMAT
                continue;
            }
            String path = uri.getPath() == null ? "" : uri.getPath();
            if (!HOST.equalsIgnoreCase(uri.getHost())) {
                // FORMAT: a texture link the game won't load
                now.add("texture " + sort + ": " + u + " isn't on " + HOST + "; the game loads skins only from Mojang's texture server, so it shows none");
                continue;
            }
            if (!path.startsWith("/texture/") || !HASH.matcher(path.substring(9)).matches()) continue;
            exists(path.substring(9).toLowerCase(Locale.ROOT), sort, u, later);
        }
        return now;
    }

    private static void exists(String hash, String sort, String link, Consumer<String> later) {
        // FORMAT: a texture that doesn't exist on Mojang's server
        String missing = "texture " + sort + ": " + link + " doesn't exist on " + HOST + "; the game shows no " + sort + " for it";
        Boolean known = EXISTS.get(hash);
        if (known != null) {
            if (!known) later.accept(missing);
            return;
        }
        if (WAITING.incrementAndGet() > QUEUE) {
            WAITING.decrementAndGet();
            return;
        }
        synchronized (Textures.class) {
            if (checker == null) {
                checker = Executors.newSingleThreadExecutor(r -> {
                    Thread t = new Thread(r, "Lullaby texture check");
                    t.setDaemon(true);
                    return t;
                });
                http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
            }
        }
        checker.execute(() -> {
            try {
                Boolean again = EXISTS.get(hash);
                boolean found;
                if (again != null) {
                    found = again;
                } else {
                    HttpRequest req = HttpRequest.newBuilder(URI.create("https://" + HOST + "/texture/" + hash))
                            .method("HEAD", HttpRequest.BodyPublishers.noBody()).timeout(Duration.ofSeconds(10)).build();
                    int status = http.send(req, HttpResponse.BodyHandlers.discarding()).statusCode();
                    if (status != 200 && status != 404) return; // can't tell (Mojang down, rate limit): no warning
                    found = status == 200;
                    EXISTS.put(hash, found);
                }
                if (!found) {
                    org.bukkit.Bukkit.getScheduler().runTask(
                            org.bukkit.Bukkit.getPluginManager().getPlugin("Lullaby"), () -> later.accept(missing));
                }
            } catch (Exception e) {
                SilentErrors.drop(e); // no network: nothing to say
            } finally {
                WAITING.decrementAndGet();
            }
        });
    }

    // ---- profiles ----

    /**
     * A profile from Lua (the profile field): a player (its slot: the online player's whole profile, an offline
     * player's UUID for vanilla to look up), a player name or UUID text (vanilla looks the skin up itself), texture
     * text in any link form, or a table { name, id, textures, texture, cape, elytra, model, properties } (vanilla's
     * own shape; textures = a texture; texture, cape and elytra are resource pack textures, model "wide" or "slim").
     */
    static ResolvableProfile profileIn(Fields a, String field, Object raw, IntFunction<Object> slots) {
        if (raw instanceof Number n) {
            UUID uuid = (UUID) slots.apply(n.intValue());
            ServerPlayer p = MinecraftServer.getServer().getPlayerList().getPlayer(uuid);
            return p != null ? ResolvableProfile.createResolved(p.getGameProfile()) : ResolvableProfile.createUnresolved(uuid);
        }
        if (raw instanceof String s) {
            if (NAME.matcher(s).matches()) return ResolvableProfile.createUnresolved(s);
            if (UUID_TEXT.matcher(s).matches()) return ResolvableProfile.createUnresolved(uuid(s));
            return parse(a, field, Map.of("properties", List.of(textures(texture(s, field)))));
        }
        if (raw instanceof io.github.kupfermeister.lullaby.lua.Wire.Table) {
            Object tree = Codecs.plain(raw, slots);
            if (tree == LuaOps.EMPTY_TABLE) tree = new LinkedHashMap<>(); // { }: the empty profile (a fresh mannequin's)
            if (!(tree instanceof Map<?, ?> map)) throw a.wrong(field, "a player, a name, a texture or a profile table", raw);
            Map<Object, Object> shape = new LinkedHashMap<>();
            List<Object> properties = new ArrayList<>();
            for (Map.Entry<?, ?> e : map.entrySet()) {
                String key = String.valueOf(e.getKey());
                Object v = e.getValue();
                switch (key) {
                    case "id" -> {
                        if (!(v instanceof String s) || !UUID_TEXT.matcher(s).matches()) throw a.wrong(field + ".id", "a UUID text", v);
                        List<Object> ints = new ArrayList<>();
                        for (int i : UUIDUtil.uuidToIntArray(uuid(s))) ints.add((double) i);
                        shape.put("id", ints);
                    }
                    case "textures" -> {
                        if (!(v instanceof String s)) throw a.wrong(field + ".textures", "a texture or texture text", v);
                        properties.add(textures(texture(s, field + ".textures")));
                    }
                    case "properties" -> {
                        if (v instanceof List<?> l) properties.addAll(l);
                        else if (v != LuaOps.EMPTY_TABLE) throw a.wrong(field + ".properties", "a list of { name, value, signature }", v);
                    }
                    case "name", "texture", "cape", "elytra", "model" -> shape.put(key, v);
                    // FORMAT: an unknown key in a profile table
                    default -> throw new IllegalArgumentException(Fields.unknownField(a.what(), field + "." + key,
                            List.of("name", "id", "textures", "texture", "cape", "elytra", "model", "properties")));
                }
            }
            if (!properties.isEmpty()) shape.put("properties", properties);
            return parse(a, field, shape);
        }
        throw a.wrong(field, "a player, a name, a UUID, a texture or a profile table", raw);
    }

    private static String texture(String s, String field) {
        JsonObject whole = decodeOrNull(s);
        if (whole != null && whole.has("textures")) return s.trim();
        return make(s, null);
    }

    private static Map<Object, Object> textures(String base64) {
        Map<Object, Object> p = new LinkedHashMap<>();
        p.put("name", "textures");
        p.put("value", base64);
        return p;
    }

    private static UUID uuid(String s) {
        String d = s.replace("-", "");
        return UUID.fromString(d.substring(0, 8) + "-" + d.substring(8, 12) + "-" + d.substring(12, 16) + "-"
                + d.substring(16, 20) + "-" + d.substring(20));
    }

    private static ResolvableProfile parse(Fields a, String field, Map<Object, Object> shape) {
        try {
            return ResolvableProfile.CODEC.parse(Codecs.lua(), shape).getOrThrow(IllegalArgumentException::new);
        } catch (IllegalArgumentException e) {
            // FORMAT: a profile vanilla refuses
            throw new IllegalArgumentException(a.what() + ": " + field + ": " + e.getMessage());
        }
    }

    /** A profile for Lua: { name, id (UUID text), textures (a texture), other properties, texture, cape, elytra, model }. */
    static Map<Object, Object> profileOut(ResolvableProfile p) {
        Object tree = ResolvableProfile.CODEC.encodeStart(Codecs.lua(), p).getOrThrow(IllegalStateException::new);
        Map<Object, Object> out = new LinkedHashMap<>();
        if (tree instanceof String name) {
            out.put("name", name);
            return out;
        }
        if (!(tree instanceof Map<?, ?> map)) return out;
        for (Map.Entry<?, ?> e : map.entrySet()) {
            String key = String.valueOf(e.getKey());
            Object v = e.getValue();
            if (key.equals("id") && v instanceof List<?> l && l.size() == 4) {
                int[] ints = new int[4];
                for (int i = 0; i < 4; i++) ints[i] = ((Number) l.get(i)).intValue();
                out.put("id", UUIDUtil.uuidFromIntArray(ints).toString());
            } else if (key.equals("properties") && v instanceof List<?> l) {
                List<Object> rest = new ArrayList<>();
                for (Object one : l) {
                    if (one instanceof Map<?, ?> m && "textures".equals(m.get("name")) && m.get("value") instanceof String b64) {
                        out.put("textures", marker(b64));
                    } else {
                        rest.add(one);
                    }
                }
                if (!rest.isEmpty()) out.put("properties", rest);
            } else {
                out.put(key, v);
            }
        }
        return out;
    }

    /** A texture inside a tree for Lua (entities.lua TREE_VALUES.texture). */
    static Map<Object, Object> marker(String base64) {
        Map<Object, Object> m = new LinkedHashMap<>();
        m.put(Boolean.TRUE, "texture");
        m.put(1.0, base64);
        return m;
    }
}
