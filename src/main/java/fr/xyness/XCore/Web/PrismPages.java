package fr.xyness.XCore.Web;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import fr.xyness.XCore.Economy.Money;
import fr.xyness.XCore.XCore;
import io.prismmc.prism.dashboard.ActionContext;
import io.prismmc.prism.dashboard.FileSource;
import io.prismmc.prism.dashboard.Result;
import io.prismmc.prism.dashboard.Tone;
import io.prismmc.prism.dashboard.View;
import io.prismmc.prism.dashboard.Viewer;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.text.Collator;
import java.text.Normalizer;
import java.text.NumberFormat;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.OfflinePlayer;
import org.bukkit.entity.Player;

/**
 * XCore's pages drawn by Prism's dashboard itself (2.3). A table or a page of figures a plugin declared with a
 * {@link WebPageSpec} is drawn with Prism's blocks, from the description XCore's own dashboard builds the page
 * from, filtered for the reader as XCore filters it: a button the reader may not use is not there. The rows and
 * the figures are read from the plugin's routes, and every button goes back through them, so XCore's permissions
 * and the plugin's own checks apply as in XCore's dashboard. What a cell shows follows XCore's dashboard: a
 * player's face, a sanction's badge, a moment, an item with its icon and the game's name.
 *
 * <p>Loaded on Prism alone, with {@link PrismBridge}, when Prism's dashboard API is 1.3 or later.</p>
 */
final class PrismPages {

    /** The hidden page a row's chart button opens. */
    static final String CHART_PAGE = "xcore-chart";
    /** The action that suggests items as the reader types: asked at each pause, so kept out of Prism's console. */
    static final String ITEMS = "xcore-items";
    /** The folder of item icons, made on demand by XCore's icon renderer. */
    static final String SPRITES = "sprites";
    /** The actions of the frame pages (configuration, XShop's grid), which no button of a drawn page may take. */
    private static final Set<String> TAKEN = Set.of("xcore", "xcore-edit", ITEMS);

    // What a button carries back: which page, which of its buttons, and what it is.
    private static final String KIND = "xcore.kind";
    private static final String MODULE = "xcore.module";
    private static final String PAGE = "xcore.page";
    private static final String KEY = "xcore.key";
    private static final String BODY = "xcore.body.";
    private static final String QUERY = "xcore.query.";

    /** The rows shown at a time when the plugin does not page them itself. */
    private static final int PAGE_ROWS = 25;
    /** The items suggested at once, as XCore's item picker lists them. */
    private static final int ITEM_LIMIT = 40;
    /** The heaviest cells of a heat map, drawn as bars: Prism has no map to draw them on. */
    private static final int HEAT_CELLS = 15;
    /** The largest file an export may hand over through Prism. */
    private static final int MAX_FILE = 16 * 1024 * 1024;

    private static final Set<String> PLAYER_KEYS = Set.of(
        "player_name", "playername", "player", "seller", "seller_name", "buyer", "buyer_name", "sender",
        "sender_name", "target", "target_name", "reporter", "reported", "staff", "staff_name", "issuer",
        "operator", "moderator", "by", "banned_by", "muted_by", "warned_by", "kicked_by", "owner",
        "high_bidder", "highest_bidder", "bidder", "reporter_name", "reported_name", "moderator_name",
        "added_by", "author", "actor", "staff_member");
    /** Values of a player column that are not players: who acts when no one does. */
    private static final Set<String> NOT_PLAYERS = Set.of("server", "console", "-", "system", "?");
    /** Sanction and transaction codes, and how loud each is, as XCore's dashboard shows them. */
    private static final Map<String, Tone> ACTION_TONES = codes();
    private static final Map<String, String[]> LISTING_TYPES = Map.of(
        "FIXED_PRICE", new String[]{"success", "buy-now"},
        "BUY_NOW", new String[]{"success", "buy-now"},
        "AUCTION", new String[]{"purple", "auction"});
    private static final Set<String> SERVER_KEYS = Set.of("server", "server_name");
    private static final Set<String> MATERIAL_KEYS = Set.of("material", "item_id", "item_material", "item_type", "itemtype");
    private static final Set<String> EXPIRY_KEYS = Set.of("expiration", "expires", "expire_date", "end_date", "duration", "expires_at", "until");

    private static final Pattern TEMPORAL = Pattern.compile(
        "(^|_)(at|date|time|since|expires|expiration|seen|login|created|registered|until|timestamp)($|_)", Pattern.CASE_INSENSITIVE);
    private static final Pattern PLAYER_NAME = Pattern.compile("[A-Za-z0-9_]{1,16}");
    private static final Pattern ADDRESSES = Pattern.compile("[\\d.:a-f]+(;[\\d.:a-f]+)+", Pattern.CASE_INSENSITIVE);
    private static final Pattern DAY = Pattern.compile("^\\d{4}-\\d{2}-\\d{2}");
    private static final Pattern DIGITS = Pattern.compile("\\d{10,13}");
    private static final Pattern MATERIAL_ID = Pattern.compile("[a-z0-9_]{1,64}");
    private static final Pattern CAMEL = Pattern.compile("([a-z0-9])([A-Z])");

    private final XCore core;
    private final WebPanel panel;
    private final PrismBridge bridge;
    /** Choices read from a plugin's routes, by reader and route, kept a minute: a page draws them for every row. */
    private final Map<String, Kept> kept = new ConcurrentHashMap<>();
    /** The items as the picker searches them, with the number of game names they were built with. */
    private volatile List<Indexed> index;
    private volatile int indexNamed = -1;

    PrismPages(XCore core, WebPanel panel, PrismBridge bridge) {
        this.core = core;
        this.panel = panel;
        this.bridge = bridge;
    }

    private static Map<String, Tone> codes() {
        Map<String, Tone> codes = new HashMap<>();
        for (String code : List.of("BUY", "PURCHASE", "BOUGHT", "UNBAN", "UNMUTE", "UNWARN", "UNIPBAN", "UNIPMUTE", "UNJAIL",
                "UNBAN_IP", "UNMUTE_IP", "UNFREEZE", "DEPOSIT", "ACTIVE")) codes.put(code, Tone.GOOD);
        for (String code : List.of("SELL", "SOLD", "BAN", "TEMPBAN", "IPBAN", "KICK", "BAN_IP", "IP_BAN", "BAN_ALTS")) codes.put(code, Tone.BAD);
        for (String code : List.of("MUTE", "TEMPMUTE", "IPMUTE", "MUTE_IP", "IP_MUTE", "WITHDRAW")) codes.put(code, Tone.WARN);
        for (String code : List.of("WARN", "REPORT", "JAIL", "FREEZE", "TRANSFER", "PAY", "SET")) codes.put(code, Tone.ACCENT);
        for (String code : List.of("NOTE", "EXPIRED", "CANCELLED")) codes.put(code, Tone.NEUTRAL);
        return Map.copyOf(codes);
    }

    // **************************************************************************
    // *                          Words and values                              *
    // **************************************************************************

    /** A dashboard string, or its key when no language file has it, as XCore's dashboard shows a missing one. */
    private String t(String key) {
        String found = known(key);
        return found != null ? found : key == null ? "" : key;
    }

    /** A dashboard string with its {name} and %name% replaced, given as pairs: name, value, name, value. */
    private String t(String key, String... pairs) {
        String text = t(key);
        for (int i = 0; i + 1 < pairs.length; i += 2) {
            String value = pairs[i + 1] == null ? "" : pairs[i + 1];
            text = text.replace("{" + pairs[i] + "}", value).replace("%" + pairs[i] + "%", value);
        }
        return text;
    }

    /** A dashboard string that exists and says something, or null. */
    private String known(String key) {
        if (key == null || key.isEmpty()) return null;
        JsonElement value = panel.dashboardStrings().get(key);
        if (value == null || !value.isJsonPrimitive()) return null;
        String text = value.getAsString();
        return text.isEmpty() ? null : text;
    }

    /** The label of a field of a row: the plugin's own word for it, else the key made readable. */
    private String fieldLabel(String key) {
        String normalized = normalizeKey(key);
        for (String candidate : new String[]{"field-" + key, "field-" + normalized, key, normalized}) {
            String found = known(candidate);
            if (found != null) return found;
        }
        return capitalize(normalized);
    }

    /** A value the server chose rather than a word, which a plugin names under value-<value>. */
    private String valueLabel(String value) {
        return known("value-" + value);
    }

    private static String normalizeKey(String key) {
        return CAMEL.matcher(key).replaceAll("$1_$2").toLowerCase(Locale.ROOT);
    }

    /** "item_uuid" and "itemUuid" both read "Item Uuid". */
    private static String capitalize(String text) {
        String spaced = CAMEL.matcher(text).replaceAll("$1 $2").replace('_', ' ');
        StringBuilder out = new StringBuilder(spaced.length());
        boolean start = true;
        for (int i = 0; i < spaced.length(); i++) {
            char c = spaced.charAt(i);
            boolean word = Character.isLetterOrDigit(c);
            out.append(start && word ? Character.toUpperCase(c) : c);
            start = !word;
        }
        return out.toString();
    }

    /** The language of XCore's dashboard strings. */
    private Locale locale() {
        String code = known("language-code");
        return code != null && code.matches("[a-z]{2,3}(-[A-Za-z]{2,4})?") ? Locale.forLanguageTag(code) : Locale.ENGLISH;
    }

    private String count(long value) {
        return NumberFormat.getIntegerInstance(locale()).format(value);
    }

    /** Bytes as XCore's dashboard writes them: gigabytes from one up, whole megabytes below. */
    private String bytes(double value) {
        boolean french = locale().getLanguage().equals("fr");
        double gigabytes = value / (1024d * 1024 * 1024);
        if (gigabytes >= 1) {
            NumberFormat format = NumberFormat.getNumberInstance(locale());
            format.setMaximumFractionDigits(1);
            return format.format(gigabytes) + (french ? " Go" : " GB");
        }
        return count(Math.round(value / (1024d * 1024))) + (french ? " Mo" : " MB");
    }

    // **************************************************************************
    // *                              JSON                                      *
    // **************************************************************************

    private static boolean isNull(JsonElement value) {
        return value == null || value.isJsonNull();
    }

    private static String str(JsonObject object, String key) {
        JsonElement value = object == null ? null : object.get(key);
        return value != null && value.isJsonPrimitive() ? value.getAsString() : "";
    }

    private static JsonArray arr(JsonObject object, String key) {
        JsonElement value = object == null ? null : object.get(key);
        return value != null && value.isJsonArray() ? value.getAsJsonArray() : new JsonArray();
    }

    private static JsonObject obj(JsonObject object, String key) {
        JsonElement value = object == null ? null : object.get(key);
        return value != null && value.isJsonObject() ? value.getAsJsonObject() : null;
    }

    private static boolean bool(JsonObject object, String key) {
        JsonElement value = object == null ? null : object.get(key);
        return value != null && value.isJsonPrimitive() && (value.getAsJsonPrimitive().isBoolean() ? value.getAsBoolean() : "true".equalsIgnoreCase(value.getAsString()));
    }

    private static List<String> strings(JsonArray array) {
        List<String> out = new ArrayList<>();
        for (JsonElement entry : array) if (entry.isJsonPrimitive() && !entry.getAsString().isEmpty()) out.add(entry.getAsString());
        return out;
    }

    private static List<JsonObject> objects(JsonArray array) {
        List<JsonObject> out = new ArrayList<>();
        for (JsonElement entry : array) if (entry.isJsonObject()) out.add(entry.getAsJsonObject());
        return out;
    }

    /** A value as text: empty for nothing, the JSON of anything that is not a single value. */
    private static String text(JsonElement value) {
        if (isNull(value)) return "";
        return value.isJsonPrimitive() ? value.getAsString() : value.toString();
    }

    private static boolean isNumber(JsonElement value) {
        return value != null && value.isJsonPrimitive() && value.getAsJsonPrimitive().isNumber();
    }

    private static boolean isString(JsonElement value) {
        return value != null && value.isJsonPrimitive() && value.getAsJsonPrimitive().isString();
    }

    private static boolean isBoolean(JsonElement value) {
        return value != null && value.isJsonPrimitive() && value.getAsJsonPrimitive().isBoolean();
    }

    /** A number, or a text that holds one; NaN otherwise. */
    private static double number(JsonElement value) {
        if (isNumber(value)) return value.getAsDouble();
        if (isString(value)) {
            try {
                return Double.parseDouble(value.getAsString().trim());
            } catch (NumberFormatException notOne) {
                return Double.NaN;
            }
        }
        return Double.NaN;
    }

    private static boolean whole(double value) {
        return value == Math.rint(value) && Math.abs(value) < 1e15;
    }

    /** The first field of a row present among keys, as XCore's dashboard picks one. */
    private static JsonElement pick(JsonObject object, List<String> keys) {
        if (object == null || keys == null) return null;
        for (String key : keys) {
            JsonElement value = object.get(key);
            if (!isNull(value)) return value;
        }
        return null;
    }

    /** What a button carries: a single value as Prism's dashboard keeps one. */
    private static Object carried(JsonElement value) {
        JsonPrimitive primitive = value.getAsJsonPrimitive();
        if (primitive.isBoolean()) return primitive.getAsBoolean();
        if (primitive.isNumber()) return primitive.getAsNumber();
        return primitive.getAsString();
    }

    /** What a button brought back, as a JSON value: a whole number stays whole. */
    private static JsonElement json(Object value) {
        if (value instanceof Boolean flag) return new JsonPrimitive(flag);
        if (value instanceof Number number) {
            double raw = number.doubleValue();
            return whole(raw) ? new JsonPrimitive((long) raw) : new JsonPrimitive(raw);
        }
        return new JsonPrimitive(String.valueOf(value));
    }

    private static String trimmed(String text) {
        return text == null ? "" : text.strip();
    }

    private static String or(String text, String fallback) {
        return text == null || text.isEmpty() ? fallback : text;
    }

    // **************************************************************************
    // *                              Moments                                   *
    // **************************************************************************

    private static boolean looksTemporal(String key) {
        return TEMPORAL.matcher(normalizeKey(key)).find();
    }

    /** Epoch milliseconds from milliseconds or seconds; null for a number that is neither. */
    private static Long epoch(double raw) {
        if (raw > 1e11) return (long) raw;
        if (raw > 1e9) return (long) (raw * 1000);
        return null;
    }

    /** A moment as modules send one: epoch milliseconds or seconds, or a database's "2026-11-18 14:30:00". */
    private static Long moment(JsonElement value) {
        if (isNumber(value)) return epoch(value.getAsDouble());
        if (!isString(value)) return null;
        String text = value.getAsString().trim();
        return DAY.matcher(text).find() ? day(text) : null;
    }

    /** A moment written as a date, with or without its time and zone; the server's zone when it names none. */
    private static Long day(String text) {
        String iso = text.replaceFirst("^(\\d{4}-\\d{2}-\\d{2}) (\\d)", "$1T$2");
        try {
            return OffsetDateTime.parse(iso).toInstant().toEpochMilli();
        } catch (DateTimeParseException notThat) {
            // next
        }
        try {
            return Instant.parse(iso).toEpochMilli();
        } catch (DateTimeParseException notThat) {
            // next
        }
        try {
            return LocalDateTime.parse(iso).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli();
        } catch (DateTimeParseException notThat) {
            // next
        }
        try {
            return iso.length() == 10 ? LocalDate.parse(iso).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli() : null;
        } catch (DateTimeParseException notThat) {
            return null;
        }
    }

    // **************************************************************************
    // *                          Items and players                             *
    // **************************************************************************

    /** The game's name of an item in the server's language, its material's name until those names arrive. */
    private String itemName(String material) {
        String id = material.toLowerCase(Locale.ROOT).replaceFirst("^minecraft:", "");
        JsonObject names = panel.minecraftNamesNow();
        String name = text(names.get("item.minecraft." + id));
        if (name.isEmpty()) name = text(names.get("block.minecraft." + id));
        return name.isEmpty() ? materialName(id) : name;
    }

    /** The name of an item a plugin described: its own name, the game's, or its material's. */
    private String itemName(JsonObject details) {
        String custom = str(details, "customName");
        if (!custom.isEmpty()) return custom;
        String key = str(details, "translationKey");
        String translated = key.isEmpty() ? "" : text(panel.minecraftNamesNow().get(key));
        if (!translated.isEmpty()) return translated;
        String shown = str(details, "displayMaterial");
        return !shown.isEmpty() ? shown : materialName(str(details, "material"));
    }

    private static String materialName(String value) {
        return value == null || value.isEmpty() ? "—" : capitalize(value.toLowerCase(Locale.ROOT).replace('_', ' '));
    }

    private static boolean isMaterialKey(String key) {
        return MATERIAL_KEYS.contains(key.toLowerCase(Locale.ROOT));
    }

    private static boolean isPlayerColumn(String key) {
        return PLAYER_KEYS.contains(key.toLowerCase(Locale.ROOT)) || PLAYER_KEYS.contains(normalizeKey(key));
    }

    /**
     * The id Prism draws a player's face from: the online player's, the one the server remembers, or on an
     * offline-mode server the one it gives that name. Null when nothing says, and the name is shown alone.
     */
    @SuppressWarnings("deprecation")
    private static UUID faceOf(String name) {
        Player online = Bukkit.getPlayerExact(name);
        if (online != null) return online.getUniqueId();
        OfflinePlayer cached = Bukkit.getOfflinePlayerIfCached(name);
        if (cached != null) return cached.getUniqueId();
        return Bukkit.getOnlineMode() ? null : UUID.nameUUIDFromBytes(("OfflinePlayer:" + name).getBytes(StandardCharsets.UTF_8));
    }

    /** An item's icon, from XCore's icon renderer: none while it is being drawn, and Prism asks again. */
    FileSource.Content sprite(String name) {
        byte[] png = panel.spriteNow(name);
        return png == null ? null : new FileSource.Content(png, "image/png");
    }

    private static String spriteOf(String id) {
        return SPRITES + "/" + id + ".png";
    }

    // **************************************************************************
    // *                        Reading XCore's routes                          *
    // **************************************************************************

    /** What one of XCore's routes answered. */
    private record Answer(int status, JsonElement json, byte[] bytes, String type, String disposition) {
        boolean ok() {
            return status >= 200 && status < 300;
        }
    }

    /** XCore keeps the reader out: they lack its permission to open its dashboard. */
    private static final class Refused extends Exception {
        Refused() {
            super(null, null, false, false);
        }
    }

    /** Sends one request to XCore's dashboard as the reader, opening their session again once if it ran out. */
    private Answer ask(Viewer viewer, String method, String path, JsonObject body) throws Exception {
        if (!path.startsWith("/api/") || path.contains("..") || path.contains("\\") || path.contains("//")) {
            throw new IllegalArgumentException("Not one of XCore's routes: " + path);
        }
        String sent = body == null ? "" : body.toString();
        String token = bridge.session(viewer, false);
        if (token == null) throw new Refused();
        HttpResponse<byte[]> response = bridge.send(token, method, path, sent);
        if (response.statusCode() == 401) {
            token = bridge.session(viewer, true);
            if (token == null) throw new Refused();
            response = bridge.send(token, method, path, sent);
        }
        String type = response.headers().firstValue("Content-Type").orElse("");
        JsonElement json = null;
        if (type.contains("json")) {
            try {
                json = JsonParser.parseString(new String(response.body(), StandardCharsets.UTF_8));
            } catch (RuntimeException unreadable) {
                json = null;
            }
        }
        return new Answer(response.statusCode(), json, response.body(), type, response.headers().firstValue("Content-Disposition").orElse(""));
    }

    /** What a route answers to the reader, or null when it failed: a part of a page fails on its own. */
    private JsonElement fetch(Viewer viewer, String path) {
        try {
            Answer answer = ask(viewer, "GET", path, null);
            return answer.ok() ? answer.json() : null;
        } catch (Exception failed) {
            return null;
        }
    }

    /** A route with parameters added; an empty one is left out, as XCore's dashboard does. */
    private static String withQuery(String path, Map<String, String> params) {
        StringBuilder query = new StringBuilder();
        for (Map.Entry<String, String> entry : params.entrySet()) {
            if (entry.getValue() == null || entry.getValue().isEmpty()) continue;
            query.append(query.isEmpty() ? "" : "&").append(encode(entry.getKey())).append('=').append(encode(entry.getValue()));
        }
        if (query.isEmpty()) return path;
        return path + (path.contains("?") ? "&" : "?") + query;
    }

    private static String encode(String text) {
        return URLEncoder.encode(text, StandardCharsets.UTF_8).replace("+", "%20");
    }

    /** What XCore or the plugin said when it refused, as XCore's dashboard says it. */
    private String refusal(Answer answer, String fallback) {
        JsonObject body = answer.json() != null && answer.json().isJsonObject() ? answer.json().getAsJsonObject() : null;
        if (answer.status() == 403 && body != null) {
            List<String> nodes = strings(arr(body, "anyOf"));
            if (nodes.isEmpty() && !str(body, "permission").isEmpty()) nodes = List.of(str(body, "permission"));
            if (!nodes.isEmpty()) return t("no-permission-action", "permission", String.join(t("permission-or"), nodes));
            if (bool(body, "operator")) return t("no-permission-operator");
        }
        if (body != null) {
            Set<String> said = new LinkedHashSet<>();
            for (String part : new String[]{"error", "message"}) {
                String text = str(body, part);
                if (!text.isEmpty()) said.add(text);
            }
            if (!said.isEmpty()) return String.join(" — ", said);
        }
        return fallback;
    }

    /** The rows of an answer, the way XCore's dashboard finds them, and how many there are in all. */
    private record Rows(List<JsonObject> rows, long total, boolean paged) {}

    private static Rows rowsOf(JsonElement data, List<String> dataKeys, List<String> totalKeys) {
        JsonArray found = null;
        if (data != null && data.isJsonArray()) {
            found = data.getAsJsonArray();
        } else if (data != null && data.isJsonObject()) {
            JsonElement named = pick(data.getAsJsonObject(), dataKeys);
            if (named != null && named.isJsonArray()) {
                found = named.getAsJsonArray();
            } else {
                for (Map.Entry<String, JsonElement> entry : data.getAsJsonObject().entrySet()) {
                    if (entry.getValue().isJsonArray()) {
                        found = entry.getValue().getAsJsonArray();
                        break;
                    }
                }
            }
        }
        List<JsonObject> rows = found == null ? new ArrayList<>() : objects(found);
        boolean paged = data != null && data.isJsonObject() && (data.getAsJsonObject().has("total") || data.getAsJsonObject().has("page"));
        long total = rows.size();
        if (paged) {
            JsonElement declared = pick(data.getAsJsonObject(), totalKeys.isEmpty() ? List.of("total", "total_count") : totalKeys);
            if (isNumber(declared)) total = (long) declared.getAsDouble();
        }
        return new Rows(rows, total, paged);
    }

    // **************************************************************************
    // *                    The page, as XCore lets the reader see it           *
    // **************************************************************************

    /** A page of a module, its description as the reader may see it. */
    private record Spot(String module, String path, JsonObject spec) {}

    /** The reader's page: refused when XCore keeps them out of its dashboard, spot null when this page is locked. */
    private record Opened(Spot spot, String token, boolean refused) {}

    private Opened open(Viewer viewer, String module, String path) {
        String token = bridge.session(viewer, false);
        JsonArray modules = token == null ? null : panel.modulesFor(token);
        if (token != null && modules == null) {
            token = bridge.session(viewer, true);
            modules = token == null ? null : panel.modulesFor(token);
        }
        if (token == null || modules == null) return new Opened(null, null, true);
        for (JsonObject entry : objects(modules)) {
            if (!module.equalsIgnoreCase(str(entry, "name"))) continue;
            for (JsonObject page : objects(arr(entry, "pages"))) {
                JsonObject spec = obj(page, "spec");
                if (path.equals(str(page, "path")) && spec != null) return new Opened(new Spot(module, path, spec), token, false);
            }
        }
        return new Opened(null, token, false);
    }

    /** Draws one of XCore's pages: a table, or a page of figures. */
    void render(View view, Viewer viewer, String module, String path) {
        Opened opened = open(viewer, module, path);
        if (opened.refused()) {
            view.notice(Tone.WARN, PrismBridge.refusal(viewer));
            return;
        }
        if (opened.spot() == null) {
            locked(view, opened.token(), module, path);
            return;
        }
        try {
            if ("stats".equals(str(opened.spot().spec(), "type"))) stats(view, viewer, opened.spot());
            else table(view, viewer, opened.spot());
        } catch (Refused refused) {
            view.notice(Tone.WARN, PrismBridge.refusal(viewer));
        }
    }

    /** What a page the reader may not open needs, as XCore's dashboard says it. */
    private void locked(View view, String token, String module, String path) {
        JsonObject me = token == null ? null : panel.describeFor(token);
        JsonObject needs = obj(obj(me, "locked"), "needs");
        List<List<String>> missing = new ArrayList<>();
        if (needs != null) {
            for (String name : needs.keySet()) {
                if (!name.equalsIgnoreCase(module)) continue;
                for (JsonElement requirement : arr(obj(needs, name), path)) {
                    if (!requirement.isJsonArray()) continue;
                    List<String> any = strings(requirement.getAsJsonArray());
                    if (!any.isEmpty()) missing.add(any);
                }
            }
        }
        StringBuilder text = new StringBuilder(t("no-access-hint"));
        if (!missing.isEmpty()) {
            List<String> parts = new ArrayList<>();
            for (List<String> any : missing) parts.add(String.join(t("permission-or"), any));
            text.append(' ').append(t(missing.size() > 1 ? "no-access-needs-all" : "no-access-needs", "permission", String.join(t("permission-and"), parts)));
        }
        text.append(' ').append(t("no-access-later"));
        view.notice(Tone.WARN, text.toString());
    }

    // **************************************************************************
    // *                              Tables                                    *
    // **************************************************************************

    /** A filter of a page: its parameter, what it says while nothing is picked, the pick, and the choices. */
    private record Filter(String param, String placeholder, String value, Map<String, String> options) {}

    private List<Filter> filters(Viewer viewer, Spot spot, Sources sources) {
        List<Filter> out = new ArrayList<>();
        for (JsonObject filter : objects(arr(spot.spec(), "filters"))) {
            String param = str(filter, "param");
            if (param.isEmpty()) continue;
            Map<String, String> options = new LinkedHashMap<>();
            for (String[] option : sources.of(filter).options()) options.putIfAbsent(option[0], option[1]);
            String value = trimmed(viewer.param(param));
            // a pick the list no longer has stays a pick, rather than vanishing from the page
            if (!value.isEmpty()) options.putIfAbsent(value, value);
            out.add(new Filter(param, t(str(filter, "placeholderKey")), value, options));
        }
        return out;
    }

    private void table(View view, Viewer viewer, Spot spot) throws Refused {
        JsonObject spec = spot.spec();
        Sources sources = new Sources(viewer);
        int pageSize = (int) Math.max(0, Math.min(500, or0(number(spec.get("pageSize")))));
        int size = pageSize > 0 ? pageSize : PAGE_ROWS;
        String search = trimmed(viewer.param("q"));
        List<Filter> filters = filters(viewer, spot, sources);
        Map<String, String> query = new LinkedHashMap<>();
        if (!search.isEmpty()) query.put("search", search);
        for (Filter filter : filters) if (!filter.value().isEmpty()) query.put(filter.param(), filter.value());

        int page = positive(viewer.param("page"));
        Rows rows = rows(viewer, spot, query, pageSize, page);
        if (rows != null && rows.paged() && pageSize > 0 && rows.rows().isEmpty() && page > 1) {
            // asked for a page past the end (rows removed meanwhile): the last one there is
            page = (int) Math.max(1, Math.ceil(rows.total() / (double) size));
            rows = rows(viewer, spot, query, pageSize, page);
        }

        List<JsonObject> shown;
        int pages;
        if (rows == null) {
            shown = List.of();
            pages = 1;
        } else if (rows.paged() && pageSize > 0) {
            shown = rows.rows();
            pages = (int) Math.max(1, Math.ceil(rows.total() / (double) size));
        } else {
            List<JsonObject> all = rows.rows();
            pages = Math.max(1, (all.size() + size - 1) / size);
            page = Math.min(page, pages);
            shown = all.subList(Math.min(all.size(), (page - 1) * size), Math.min(all.size(), page * size));
        }
        if (rows != null) view.subtitle(t("results-count", "count", count(rows.total())));

        pageButtons(view, spot, query, sources);
        if (rows == null) {
            view.notice(Tone.BAD, t(or(str(spec, "errorKey"), "failed-to-load-data")));
            return;
        }

        boolean narrowed = !query.isEmpty();
        boolean searchable = !str(spec, "searchKey").isEmpty() || !filters.isEmpty();
        String placeholder = !str(spec, "searchKey").isEmpty() ? t(str(spec, "searchKey")) : t("search");
        List<JsonObject> actions = new ArrayList<>();
        for (JsonObject action : objects(arr(spec, "actions"))) if (!"pick".equals(str(action, "kind"))) actions.add(action);
        int at = page;
        int count = pages;
        view.table(table -> {
            if (searchable) table.query("q", placeholder, search.isEmpty() ? null : search);
            for (Filter filter : filters) table.filter(filter.param(), filter.placeholder(), filter.value().isEmpty() ? null : filter.value(), filter.options());
            table.empty(narrowed ? t("no-match") : t(or(str(spec, "emptyKey"), "no-data-found")));
            rowsInto(table, spec, shown, spot, actions, sources);
            if (count > 1) table.paging(at, count);
        });
    }

    private static double or0(double value) {
        return Double.isNaN(value) ? 0 : value;
    }

    /** A page number from the address: 1 when it holds none. */
    private static int positive(String text) {
        try {
            return text == null ? 1 : Math.max(1, Math.min(100_000, Integer.parseInt(text.strip())));
        } catch (NumberFormatException notOne) {
            return 1;
        }
    }

    /** One page of a table's rows, as the page asks its route for them; null when the route failed. */
    private Rows rows(Viewer viewer, Spot spot, Map<String, String> query, int pageSize, int page) throws Refused {
        JsonObject spec = spot.spec();
        Map<String, String> params = new LinkedHashMap<>();
        if (pageSize > 0) {
            params.put("page", String.valueOf(page));
            params.put("limit", String.valueOf(pageSize));
        }
        params.putAll(query);
        try {
            Answer answer = ask(viewer, "GET", withQuery(str(spec, "endpoint"), params), null);
            if (!answer.ok()) return null;
            return rowsOf(answer.json(), strings(arr(spec, "dataKeys")), strings(arr(spec, "totalKeys")));
        } catch (Refused refused) {
            throw refused;
        } catch (Exception failed) {
            return null;
        }
    }

    /**
     * Rows into a table, laid out as XCore's dashboard lays them: the columns the page names, in its order, or
     * every field the rows have; the item first, else the first player; the row's buttons last.
     */
    private void rowsInto(View.Table table, JsonObject spec, List<JsonObject> rows, Spot spot, List<JsonObject> actions, Sources sources) {
        List<String> declared = strings(arr(spec, "columns"));
        boolean named = !declared.isEmpty();
        boolean withItem = !named && rows.stream().anyMatch(row -> obj(row, "itemDetails") != null);
        List<String> keys = named ? new ArrayList<>(declared) : columnsOf(rows);
        // Rows that mix whole items and bare materials show both in the one item column, when no row has both.
        String material = withItem ? keys.stream().filter(PrismPages::isMaterialKey).findFirst().orElse(null) : null;
        boolean folded = material != null && rows.stream().noneMatch(row -> obj(row, "itemDetails") != null && !text(row.get(material)).isEmpty());
        if (folded) keys.remove(material);
        if (!withItem && !named) {
            String lead = keys.stream().filter(PrismPages::isPlayerColumn).findFirst().orElse(null);
            if (lead != null && !keys.get(0).equals(lead)) {
                keys.remove(lead);
                keys.add(0, lead);
            }
        }
        boolean buttons = !actions.isEmpty() && rows.stream().anyMatch(row -> actions.stream().anyMatch(action -> applies(action, row)));

        if (withItem) table.column(t("item"));
        for (String key : keys) table.column(named && key.equals("item") ? t("item") : fieldLabel(key));
        if (buttons) table.column("");

        for (JsonObject row : rows) {
            View.Row line = table.row();
            if (withItem) {
                JsonObject details = obj(row, "itemDetails");
                boolean bare = folded && (details == null || str(details, "material").isEmpty()) && isString(row.get(material)) && !text(row.get(material)).isEmpty();
                if (bare) materialCell(line, text(row.get(material)));
                else itemCell(line, details);
            }
            for (String key : keys) {
                if (named && key.equals("item")) itemColumn(line, row);
                else cell(line, key, row.get(key));
            }
            if (buttons) rowButtons(line, spot, actions, row, sources);
        }
    }

    /**
     * The columns of a set of rows: every field any of them has, in the order they first appear. A field that
     * holds an object or a list has nothing a cell can show; the item gets a column of its own.
     */
    private static List<String> columnsOf(List<JsonObject> rows) {
        Map<String, Boolean> seen = new LinkedHashMap<>();
        for (JsonObject row : rows.subList(0, Math.min(200, rows.size()))) {
            for (Map.Entry<String, JsonElement> entry : row.entrySet()) {
                if (entry.getKey().equals("itemDetails")) continue;
                JsonElement value = entry.getValue();
                Boolean object = isNull(value) ? null : value.isJsonObject() || value.isJsonArray();
                if (!seen.containsKey(entry.getKey()) || seen.get(entry.getKey()) == null) seen.put(entry.getKey(), object);
            }
        }
        List<String> keys = new ArrayList<>();
        for (Map.Entry<String, Boolean> entry : seen.entrySet()) if (!Boolean.TRUE.equals(entry.getValue())) keys.add(entry.getKey());
        return keys;
    }

    /** The item column a page names: the row's item, else the material one of its fields names, else its own field. */
    private void itemColumn(View.Row line, JsonObject row) {
        JsonObject details = obj(row, "itemDetails");
        if (details != null && !str(details, "material").isEmpty()) {
            itemCell(line, details);
            return;
        }
        for (Map.Entry<String, JsonElement> entry : row.entrySet()) {
            if (isMaterialKey(entry.getKey()) && isString(entry.getValue()) && !entry.getValue().getAsString().isEmpty()) {
                materialCell(line, entry.getValue().getAsString());
                return;
            }
        }
        cell(line, "item", row.get("item"));
    }

    /** How one field of a row is shown, as XCore's dashboard shows it. */
    private void cell(View.Row line, String key, JsonElement value) {
        String lower = key.toLowerCase(Locale.ROOT);
        String plain = isNull(value) ? "" : text(value);

        if (isString(value) && !plain.isEmpty() && isPlayerColumn(key)) {
            if (NOT_PLAYERS.contains(plain.toLowerCase(Locale.ROOT)) || !PLAYER_NAME.matcher(plain).matches()) {
                line.text(plain, Tone.NEUTRAL);
                return;
            }
            UUID face = faceOf(plain);
            if (face != null) line.player(face, plain);
            else line.text(plain);
            return;
        }
        if ((lower.equals("action") || lower.equals("type") || lower.equals("punishment_type") || lower.equals("sanction")) && !plain.isEmpty() && value.isJsonPrimitive()) {
            String code = plain.toUpperCase(Locale.ROOT).replaceAll("[\\s-]+", "_");
            Tone tone = ACTION_TONES.get(code);
            if (tone != null) {
                line.badge(or(valueLabel(plain), or(valueLabel(code), plain.toUpperCase(Locale.ROOT))), tone);
                return;
            }
        }
        if ((lower.equals("listing_type") || lower.equals("listingtype") || lower.equals("sale_type")) && !plain.isEmpty()) {
            String[] known = LISTING_TYPES.get(plain.toUpperCase(Locale.ROOT).replace(' ', '_'));
            if (known != null) {
                line.badge(t(known[1]), toneOf(known[0]));
                return;
            }
        }
        if (lower.equals("active") || lower.equals("status")) {
            String state = isNull(value) ? "null" : plain.toLowerCase(Locale.ROOT);
            if (Set.of("true", "1", "active", "yes").contains(state)) {
                line.badge(t("active"), Tone.GOOD);
                return;
            }
            if (Set.of("false", "0", "expired", "no", "inactive").contains(state)) {
                line.badge(t("expired"), Tone.NEUTRAL);
                return;
            }
        }
        if (EXPIRY_KEYS.contains(lower) && permanent(value)) {
            line.badge(t("permanent"), Tone.BAD);
            return;
        }
        if (MATERIAL_KEYS.contains(lower) && isString(value) && !plain.isEmpty()) {
            materialCell(line, plain);
            return;
        }
        if (SERVER_KEYS.contains(lower) && (plain.isEmpty() || plain.equals("null") || plain.equals("global"))) {
            line.badge(t("global"), Tone.ACCENT);
            return;
        }
        if (isNull(value) || plain.isEmpty() || !value.isJsonPrimitive()) {
            line.text("—", Tone.NEUTRAL);
            return;
        }
        if (isBoolean(value)) {
            boolean on = value.getAsBoolean();
            line.text(t(on ? "label-yes" : "label-no"), on ? Tone.GOOD : Tone.NEUTRAL);
            return;
        }
        if (isNumber(value)) {
            double number = value.getAsDouble();
            Long at = looksTemporal(key) && number > 1e9 ? epoch(number) : null;
            if (at != null) line.time(at);
            else if (whole(number)) line.number(number);
            else line.number(number, 2);
            return;
        }
        if (DAY.matcher(plain).find()) {
            Long at = day(plain);
            if (at != null) {
                line.time(at);
                return;
            }
        }
        String named = valueLabel(plain);
        if (named != null) {
            line.text(named);
            return;
        }
        // a reason nobody gave is stored as the word "none"
        if (lower.equals("reason") && plain.equalsIgnoreCase("none")) {
            line.text("—", Tone.NEUTRAL);
            return;
        }
        // addresses kept as one text, "a;b;c", read as a list
        if (ADDRESSES.matcher(plain).matches()) {
            line.text(String.join(", ", plain.split(";")));
            return;
        }
        if (plain.length() > 60) {
            line.text(plain.substring(0, 59).strip() + "…").hint(plain);
            return;
        }
        line.text(plain);
    }

    private static boolean permanent(JsonElement value) {
        if (isNull(value)) return true;
        if (!value.isJsonPrimitive()) return false;
        if (isNumber(value)) return value.getAsDouble() == -1;
        String text = value.getAsString().trim().toLowerCase(Locale.ROOT);
        return text.isEmpty() || text.equals("-1") || text.equals("none") || text.equals("null") || text.equals("permanent") || text.equals("never");
    }

    /** XCore's colour names as Prism's tones. */
    private static Tone toneOf(String color) {
        return switch (color == null ? "" : color.toLowerCase(Locale.ROOT)) {
            case "success", "green" -> Tone.GOOD;
            case "danger", "red" -> Tone.BAD;
            case "warning", "orange", "yellow" -> Tone.WARN;
            case "neutral", "" -> Tone.NEUTRAL;
            default -> Tone.ACCENT;
        };
    }

    /** A button's style as its tone: only the ones that mean something. */
    private static Tone styleTone(String style) {
        return switch (style == null ? "" : style) {
            case "danger" -> Tone.BAD;
            case "success" -> Tone.GOOD;
            case "warning" -> Tone.WARN;
            default -> null;
        };
    }

    /** A bare material: its icon and the game's name for it. */
    private void materialCell(View.Row line, String material) {
        String id = material.toLowerCase(Locale.ROOT).replaceFirst("^minecraft:", "");
        if (!MATERIAL_ID.matcher(id).matches()) {
            line.text(material);
            return;
        }
        line.icon(spriteOf(id), itemName(id)).hint("minecraft:" + id);
    }

    /** An item a plugin described: its icon, its name and amount, and the game's tooltip on hover. */
    private void itemCell(View.Row line, JsonObject details) {
        String material = details == null ? "" : str(details, "material");
        if (material.isEmpty()) {
            line.text("—", Tone.NEUTRAL);
            return;
        }
        String id = material.toLowerCase(Locale.ROOT).replaceFirst("^minecraft:", "");
        String name = itemName(details);
        long amount = (long) or0(number(details.get("amount")));
        String shown = amount > 1 ? name + " ×" + count(amount) : name;
        if (MATERIAL_ID.matcher(id).matches()) line.icon(spriteOf(id), shown);
        else line.text(shown);
        line.hint(tooltip(details, name, amount));
    }

    /** The game's tooltip for an item, as lines: name, enchantments, lore, durability, amount. */
    private String tooltip(JsonObject details, String name, long amount) {
        List<String> lines = new ArrayList<>();
        lines.add(name);
        for (JsonObject enchant : objects(arr(details, "enchantments"))) {
            lines.add(str(enchant, "name") + " " + roman((int) or0(number(enchant.get("level")))));
        }
        for (JsonElement lore : arr(details, "lore")) {
            String line = text(lore);
            if (!line.isEmpty()) lines.add(line);
        }
        double damage = number(details.get("damage"));
        double durability = number(details.get("maxDurability"));
        if (!Double.isNaN(damage) && durability > 0) lines.add(t("durability") + (long) (durability - damage) + "/" + (long) durability);
        if (amount > 1) lines.add(t("amount") + amount);
        return String.join("\n", lines);
    }

    private static String roman(int value) {
        if (value <= 0 || value > 10) return String.valueOf(value);
        String[] letters = {"", "I", "II", "III", "IV", "V", "VI", "VII", "VIII", "IX", "X"};
        return letters[value];
    }

    // **************************************************************************
    // *                          Buttons and forms                             *
    // **************************************************************************

    /**
     * The id of the Prism action a button of a drawn page sends: named after what it does, so Prism's console
     * reads "unban" rather than one name for every button. Prism checks nothing by it: the page and the button
     * it carries are found again, as the reader may now see them.
     */
    static String actionId(String labelKey) {
        String slug = labelKey == null ? "" : labelKey.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_.-]+", "-").replaceAll("^[^a-z0-9]+|-+$", "");
        if (slug.isEmpty()) slug = "action";
        if (slug.length() > 60) slug = slug.substring(0, 60);
        return TAKEN.contains(slug) ? slug + "-button" : slug;
    }

    /** The actions a page's buttons send, to register before anyone presses one. */
    static Set<String> actionIds(JsonObject spec) {
        Set<String> ids = new LinkedHashSet<>();
        for (JsonObject action : objects(arr(spec, "actions"))) {
            String kind = str(action, "kind");
            if (!kind.equals("chart") && !kind.equals("pick")) ids.add(actionId(str(action, "labelKey")));
        }
        for (JsonObject button : objects(arr(spec, "buttons"))) ids.add(actionId(str(button, "labelKey")));
        JsonObject form = obj(spec, "form");
        if (form != null) ids.add(actionId(str(form, "titleKey")));
        JsonObject bulk = obj(spec, "bulk");
        if (bulk != null) ids.add(actionId(str(bulk, "labelKey")));
        return ids;
    }

    /** How a button is found again: what it sends, and to where. */
    private static String keyOf(JsonObject button) {
        return str(button, "endpoint") + "#" + str(button, "labelKey");
    }

    private static JsonObject find(JsonArray buttons, String key) {
        for (JsonObject button : objects(buttons)) if (keyOf(button).equals(key)) return button;
        return null;
    }

    /** Whether a row keeps a button only some rows have: "stop" on what runs, "restore" on what was removed. */
    private static boolean applies(JsonObject action, JsonObject row) {
        JsonObject rule = obj(action, "when");
        if (rule == null || str(rule, "field").isEmpty()) return true;
        JsonElement held = row.get(str(rule, "field"));
        String value = isNull(held) ? "" : text(held);
        for (JsonElement allowed : arr(rule, "values")) if (text(allowed).equals(value)) return true;
        return false;
    }

    /** What a row is about, for the heading of what its button opens: "Unban SlimeGolem?". */
    private String targetOf(JsonObject action, JsonObject row) {
        for (String key : strings(arr(action, "idFrom"))) {
            JsonElement value = row == null ? null : row.get(key);
            if (isNull(value) || text(value).isEmpty()) continue;
            return isMaterialKey(key) && isString(value) ? itemName(value.getAsString()) : text(value);
        }
        return "";
    }

    /** The heading of what a row's button opens, and the line under it when the heading does not name the row. */
    private String[] heading(JsonObject action, String label, String about) {
        String titleKey = str(action, "titleKey");
        if (!titleKey.isEmpty()) {
            String raw = t(titleKey);
            String sub = !about.isEmpty() && !raw.contains("{target}") && !raw.contains("%target%") ? about : "";
            return new String[]{t(titleKey, "action", label, "target", about), sub};
        }
        if ("chart".equals(str(action, "kind")) || arr(action, "fields").size() > 0) {
            return new String[]{about.isEmpty() ? label : t("action-target", "action", label, "target", about), ""};
        }
        return new String[]{about.isEmpty() ? t("confirm-action") : t("confirm-action-target", "action", label, "target", about), ""};
    }

    /** A row's buttons, those that apply to it. */
    private void rowButtons(View.Row line, Spot spot, List<JsonObject> actions, JsonObject row, Sources sources) {
        List<JsonObject> applying = new ArrayList<>();
        for (JsonObject action : actions) if (applies(action, row)) applying.add(action);
        if (applying.isEmpty()) {
            line.text("");
            return;
        }
        line.buttons(buttons -> {
            for (JsonObject action : applying) rowButton(buttons, spot, action, row, sources);
        });
    }

    private void rowButton(View.Buttons buttons, Spot spot, JsonObject action, JsonObject row, Sources sources) {
        String label = t(str(action, "labelKey"));
        String about = targetOf(action, row);
        String[] heading = heading(action, label, about);
        // the parameters the button reads off its row; a constant is the server's to add
        Map<String, JsonElement> body = new LinkedHashMap<>();
        for (JsonObject param : objects(arr(action, "body"))) {
            List<String> from = strings(arr(param, "from"));
            if (from.size() == 1 && from.get(0).startsWith("=")) continue;
            JsonElement value = pick(row, from);
            if (value != null && value.isJsonPrimitive()) body.put(str(param, "param"), value);
        }

        if ("chart".equals(str(action, "kind"))) {
            View.Button open = buttons.open(label, CHART_PAGE).with("xm", spot.module()).with("xp", spot.path()).with("xk", keyOf(action));
            if (!about.isEmpty()) open.with("xt", about);
            body.forEach((name, value) -> open.with("q." + name, carried(value)));
            return;
        }

        View.Button button = buttons.action(label, actionId(str(action, "labelKey")))
            .with(KIND, "run").with(MODULE, spot.module()).with(PAGE, spot.path()).with(KEY, keyOf(action));
        body.forEach((name, value) -> button.with(BODY + name, carried(value)));
        Tone tone = styleTone(str(action, "style"));
        if (tone != null) button.tone(tone);
        JsonArray fields = arr(action, "fields");
        if (fields.size() > 0) {
            button.form(form -> {
                form.title(heading[0]);
                if (!heading[1].isEmpty()) form.intro(heading[1]);
                fields(form, fields, row, sources);
            });
        } else {
            button.confirm(heading[0]);
        }
    }

    /** The buttons of a page as a whole: the one that clears everything, those it declares, the creation form. */
    private void pageButtons(View view, Spot spot, Map<String, String> query, Sources sources) {
        JsonObject spec = spot.spec();
        JsonObject bulk = obj(spec, "bulk");
        List<JsonObject> declared = objects(arr(spec, "buttons"));
        JsonObject create = obj(spec, "form");
        if (bulk == null && declared.isEmpty() && create == null) return;
        view.buttons(buttons -> {
            if (bulk != null) {
                String label = t(str(bulk, "labelKey"));
                boolean danger = "danger".equals(str(bulk, "style"));
                View.Button button = buttons.action(label, actionId(str(bulk, "labelKey")))
                    .with(KIND, "bulk").with(MODULE, spot.module()).with(PAGE, spot.path())
                    .confirm(t(str(bulk, "confirmKey")));
                icon(button, danger ? "trash" : "restart");
                Tone tone = styleTone(str(bulk, "style"));
                if (tone != null) button.tone(tone);
            }
            for (JsonObject button : declared) pageButton(buttons, spot, button, query, sources);
            if (create != null) {
                String label = t(str(create, "titleKey"));
                View.Button button = buttons.action(label, actionId(str(create, "titleKey")))
                    .with(KIND, "create").with(MODULE, spot.module()).with(PAGE, spot.path())
                    .tone("danger".equals(str(create, "style")) ? Tone.BAD : Tone.ACCENT)
                    .form(form -> {
                        form.title(label);
                        fields(form, arr(create, "fields"), null, sources);
                    });
                icon(button, "plus");
            }
        });
    }

    private void pageButton(View.Buttons buttons, Spot spot, JsonObject declared, Map<String, String> query, Sources sources) {
        String label = t(str(declared, "labelKey"));
        boolean reads = "download".equals(str(declared, "kind"));
        JsonArray fields = arr(declared, "fields");
        String confirmKey = str(declared, "confirmKey");
        String style = str(declared, "style");
        String glyph = iconOf(str(declared, "icon"), reads ? "download" : "danger".equals(style) ? "trash" : fields.size() > 0 ? "config" : "restart");
        View.Button button = buttons.action(label, actionId(str(declared, "labelKey")))
            .with(KIND, "button").with(MODULE, spot.module()).with(PAGE, spot.path()).with(KEY, keyOf(declared));
        icon(button, glyph);
        Tone tone = styleTone(style);
        if (tone != null) button.tone(tone);
        // a download carries what the reader is looking at: the search, the filters
        if (reads) query.forEach((name, value) -> button.with(QUERY + name, value));
        if (fields.size() > 0) {
            button.form(form -> {
                form.title(label);
                if (!confirmKey.isEmpty()) form.intro(t(confirmKey));
                fields(form, fields, null, sources);
            });
        } else if (!reads || !confirmKey.isEmpty()) {
            button.confirm(confirmKey.isEmpty() ? label : t(confirmKey));
        }
    }

    /**
     * XCore's icon names (the dashboard's set) as Prism's, by what they show; the fallback for one Prism has no
     * likeness of, which is always one of Prism's.
     */
    private static String iconOf(String xcore, String fallback) {
        String name = xcore == null || xcore.isEmpty() ? fallback : xcore.toLowerCase(Locale.ROOT);
        String[][] pairs = {
            {"download", "download"}, {"upload", "upload"}, {"trash", "trash"}, {"refresh", "restart"}, {"rotate", "restart"},
            {"restart", "restart"}, {"slider", "config"}, {"setting", "config"}, {"config", "config"}, {"plus", "plus"},
            {"pencil", "edit"}, {"edit", "edit"}, {"send", "send"}, {"check", "check"}, {"play", "play"}, {"stop", "stop"},
            {"square", "stop"}, {"save", "save"}, {"undo", "undo"}, {"gift", "gift"}, {"key", "key"}, {"lock", "lock"},
            {"user", "user"}, {"coin", "coin"}, {"dollar", "coin"}, {"wallet", "coin"}, {"banknote", "coin"}, {"shield", "shield"}, {"ban", "shield"},
            {"cart", "cart"}, {"shop", "cart"}, {"chart", "chart"}, {"list", "list"}, {"eye", "eye"}, {"globe", "globe"},
            {"clock", "clock"}, {"timer", "clock"}, {"calendar", "calendar"}, {"link", "link"}, {"bell", "bell"},
            {"star", "star"}, {"flag", "flag"}, {"heart", "heart"}, {"message", "chat"}, {"chat", "chat"}, {"home", "home"},
            {"zap", "bolt"}, {"bolt", "bolt"}, {"server", "server"}, {"search", "search"}, {"external", "external"},
            {"package", "pack"}, {"box", "pack"}, {"archive", "backup"}, {"x", "close"}};
        for (String[] pair : pairs) if (name.equals(pair[0]) || name.startsWith(pair[0] + "-") || name.contains(pair[0]) && pair[0].length() > 2) return pair[1];
        return fallback;
    }

    /** An icon on a button: one Prism does not know leaves the button without one rather than the page undrawn. */
    private static void icon(View.Button button, String name) {
        try {
            button.icon(name);
        } catch (IllegalArgumentException unknown) {
            // a Prism older or newer than this list: the label says enough
        }
    }

    /**
     * A form's fields, as XCore's dashboard opens them: from a row, each starts on what the row holds (the first of
     * the row fields it names, or the one of its own key), and otherwise on its declared value.
     */
    private void fields(View.Form form, JsonArray fields, JsonObject row, Sources sources) {
        for (JsonObject field : objects(fields)) {
            String key = str(field, "key");
            if (key.isEmpty()) continue;
            String label = t(str(field, "labelKey"));
            String type = or(str(field, "type"), "text");
            String placeholder = str(field, "placeholderKey").isEmpty() ? "" : t(str(field, "placeholderKey"));
            String help = str(field, "helpKey").isEmpty() ? "" : t(str(field, "helpKey"));
            boolean required = bool(field, "required");
            List<String> from = strings(arr(field, "from"));
            JsonElement held = row == null ? null : pick(row, from.isEmpty() ? List.of(key) : from);
            String value = held != null && held.isJsonPrimitive() && !held.getAsString().isEmpty() ? held.getAsString() : str(field, "value");
            View.Field made = switch (type) {
                case "toggle" -> form.toggle(key, label).value("true".equalsIgnoreCase(value) || "1".equals(value));
                case "number" -> {
                    View.Field number = form.number(key, label);
                    if (isNumber(field.get("min"))) number.min(field.get("min").getAsDouble());
                    if (isNumber(field.get("max"))) number.max(field.get("max").getAsDouble());
                    if (isNumber(field.get("step"))) number.step(field.get("step").getAsDouble());
                    if (!value.isEmpty()) number.value(value);
                    yield number;
                }
                case "textarea" -> {
                    View.Field area = form.textarea(key, label);
                    if (!value.isEmpty()) area.value(value);
                    yield area;
                }
                case "select" -> choice(form.select(key, label), required, placeholder, value, sources.of(field));
                case "currency" -> choice(form.select(key, label), required, placeholder, value, sources.currencies());
                case "item" -> {
                    // shown by its name, which the server reads back as the item
                    View.Field item = form.text(key, label).search(ITEMS);
                    if (!value.isEmpty()) item.value(itemShown(value));
                    yield item;
                }
                default -> {
                    View.Field text = form.text(key, label);
                    if (!value.isEmpty()) text.value(value);
                    yield text;
                }
            };
            boolean chooses = type.equals("select") || type.equals("currency") || type.equals("toggle");
            if (!placeholder.isEmpty() && !chooses) made.placeholder(placeholder);
            if (!help.isEmpty()) made.help(help);
            if (required && !type.equals("toggle")) made.required();
        }
    }

    /**
     * A list of choices. What the row holds stays a choice even when the list no longer has it, and the server's
     * preferred choice only fills a field that has to be answered: one that may be left empty starts empty.
     */
    private View.Field choice(View.Field select, boolean required, String placeholder, String value, Choices choices) {
        String first = !value.isEmpty() ? value : required ? choices.preferred() : "";
        if (!required || first.isEmpty()) select.option("", placeholder.isEmpty() ? t(required ? "choose" : "not-set") : placeholder);
        boolean listed = choices.options().stream().anyMatch(option -> option[0].equals(first));
        if (!first.isEmpty() && !listed) select.option(first, first);
        for (String[] option : choices.options()) select.option(option[0], option[1]);
        select.value(first);
        return select;
    }

    /** An item held as its material, shown by its name. */
    private String itemShown(String value) {
        String id = value.strip().toLowerCase(Locale.ROOT).replaceFirst("^minecraft:", "");
        return MATERIAL_ID.matcher(id).matches() && Material.matchMaterial(id) != null ? itemName(id) : value;
    }

    // **************************************************************************
    // *                       Choices of forms and filters                     *
    // **************************************************************************

    /** Choices, value and label, in order, and the one to start on when nothing else says. */
    private record Choices(List<String[]> options, String preferred) {}

    private record Kept(Choices choices, long at) {}

    /** The lists of choices one drawing needs, each read once. */
    private final class Sources {
        private final Viewer viewer;
        private final Map<String, Choices> read = new HashMap<>();
        private Choices currencies;

        Sources(Viewer viewer) {
            this.viewer = viewer;
        }

        /** A field's or a filter's choices: its own, or those its route answers with. */
        Choices of(JsonObject field) {
            JsonObject from = obj(field, "optionsFrom");
            if (from == null || str(from, "endpoint").isEmpty()) {
                List<String[]> options = new ArrayList<>();
                for (JsonObject option : objects(arr(field, "options"))) {
                    options.add(new String[]{str(option, "value"), t(str(option, "labelKey"))});
                }
                return new Choices(options, "");
            }
            return read.computeIfAbsent(from.toString(), ignored -> load(viewer, from));
        }

        /** The server's currencies, each shown with a sum written in it, and the one prices are in by default. */
        Choices currencies() {
            if (currencies == null) {
                Money money = core.money();
                List<String[]> options = new ArrayList<>();
                for (String id : money.currencies()) {
                    String sample = money.format(id, 1234.5);
                    options.add(new String[]{id, sample == null || sample.isEmpty() ? id : id + " · " + sample});
                }
                currencies = new Choices(options, Objects.requireNonNullElse(money.defaultCurrency(), ""));
            }
            return currencies;
        }
    }

    /** Choices a route answers with, as XCore's dashboard reads them; kept a minute for the same reader. */
    private Choices load(Viewer viewer, JsonObject source) {
        // Under the exact name, like the bridge's sessions: two readers whose names differ by case see what each may.
        String key = viewer.name() + "\n" + source;
        long now = System.currentTimeMillis();
        Kept known = kept.get(key);
        if (known != null && now - known.at() < 60_000) return known.choices();
        JsonElement data = fetch(viewer, str(source, "endpoint"));
        if (data == null) return new Choices(List.of(), "");
        JsonArray rows = null;
        if (data.isJsonArray()) {
            rows = data.getAsJsonArray();
        } else if (data.isJsonObject()) {
            JsonObject object = data.getAsJsonObject();
            String dataKey = str(source, "dataKey");
            if (!dataKey.isEmpty() && object.get(dataKey) != null && object.get(dataKey).isJsonArray()) {
                rows = object.getAsJsonArray(dataKey);
            } else {
                for (Map.Entry<String, JsonElement> entry : object.entrySet()) {
                    if (entry.getValue().isJsonArray()) {
                        rows = entry.getValue().getAsJsonArray();
                        break;
                    }
                }
            }
        }
        List<String[]> options = new ArrayList<>();
        String valueField = str(source, "valueField");
        String labelField = str(source, "labelField");
        for (JsonElement row : rows == null ? new JsonArray() : rows) {
            JsonElement value = row.isJsonObject() ? row.getAsJsonObject().get(valueField) : row;
            if (isNull(value) || !value.isJsonPrimitive() || value.getAsString().isEmpty()) continue;
            JsonElement label = row.isJsonObject() && !labelField.isEmpty() ? row.getAsJsonObject().get(labelField) : null;
            String shown = isNull(label) || text(label).isEmpty() ? value.getAsString() : text(label);
            options.add(new String[]{value.getAsString(), shown});
        }
        Choices choices = new Choices(Collections.unmodifiableList(options), "");
        if (kept.size() > 500) kept.clear();
        kept.put(key, new Kept(choices, now));
        return choices;
    }

    // **************************************************************************
    // *                        What a button does                              *
    // **************************************************************************

    /** Every button of a drawn page: found again on the page as the reader may now see it, then sent. */
    Result act(ActionContext context) {
        Viewer viewer = context.viewer();
        Opened opened = open(viewer, context.string(MODULE, ""), context.string(PAGE, ""));
        if (opened.refused()) return Result.error(PrismBridge.refusal(viewer)).refresh(false);
        if (opened.spot() == null) return Result.error(t("no-access-hint")).refresh(true);
        JsonObject spec = opened.spot().spec();
        try {
            return switch (context.string(KIND, "")) {
                case "run" -> run(context, viewer, spec);
                case "button" -> button(context, viewer, spec);
                case "create" -> create(context, viewer, spec);
                case "bulk" -> bulk(context, viewer, spec);
                default -> gone();
            };
        } catch (Refused refused) {
            return Result.error(PrismBridge.refusal(viewer)).refresh(false);
        } catch (Exception failed) {
            return Result.error(t("action-failed")).refresh(false);
        }
    }

    /** The button is no longer on the page: the page is drawn again as it now is. */
    private Result gone() {
        return Result.error(t("action-failed")).refresh(true);
    }

    private Result run(ActionContext context, Viewer viewer, JsonObject spec) throws Exception {
        JsonObject action = find(arr(spec, "actions"), context.string(KEY, ""));
        String kind = action == null ? "" : str(action, "kind");
        if (action == null || kind.equals("chart") || kind.equals("pick")) return gone();
        JsonObject body = new JsonObject();
        declared(arr(action, "body"), context, body);
        String problem = values(context, arr(action, "fields"), body, true);
        if (problem != null) return Result.error(problem).refresh(false);
        Answer answer = ask(viewer, "POST", str(action, "endpoint"), body);
        if (!answer.ok()) return Result.error(refusal(answer, t("action-failed"))).refresh(false);
        JsonElement reload = action.get("reload");
        return Result.ok(t("action-completed-successfully")).refresh(reload == null || !reload.isJsonPrimitive() || reload.getAsBoolean());
    }

    private Result button(ActionContext context, Viewer viewer, JsonObject spec) throws Exception {
        JsonObject button = find(arr(spec, "buttons"), context.string(KEY, ""));
        if (button == null) return gone();
        JsonObject body = new JsonObject();
        declared(arr(button, "body"), context, body);
        String problem = values(context, arr(button, "fields"), body, true);
        if (problem != null) return Result.error(problem).refresh(false);
        String endpoint = str(button, "endpoint");
        if (!"download".equals(str(button, "kind"))) {
            Answer answer = ask(viewer, "POST", endpoint, body);
            if (!answer.ok()) return Result.error(refusal(answer, t("action-failed"))).refresh(false);
            return Result.ok(t("action-completed-successfully")).refresh(true);
        }
        Map<String, String> query = new LinkedHashMap<>();
        List<String> allowed = new ArrayList<>(List.of("search"));
        for (JsonObject filter : objects(arr(spec, "filters"))) allowed.add(str(filter, "param"));
        for (String name : allowed) query.put(name, trimmed(context.string(QUERY + name)));
        for (Map.Entry<String, JsonElement> entry : body.entrySet()) query.put(entry.getKey(), text(entry.getValue()));
        Answer answer = ask(viewer, "GET", withQuery(endpoint, query), null);
        if (!answer.ok()) return Result.error(refusal(answer, t("download-failed"))).refresh(false);
        // a page of the dashboard rather than a file: the route is not there
        if (answer.disposition().isEmpty() && answer.type().contains("text/html")) return Result.error(t("download-failed")).refresh(false);
        if (answer.bytes().length > MAX_FILE) return Result.error(t("download-failed")).refresh(false);
        String type = answer.type().isEmpty() ? "application/octet-stream" : answer.type().split(";")[0].strip();
        return Result.ok().file(fileName(answer.disposition(), endpoint), type, answer.bytes()).refresh(false);
    }

    private Result create(ActionContext context, Viewer viewer, JsonObject spec) throws Exception {
        JsonObject form = obj(spec, "form");
        if (form == null) return gone();
        JsonObject body = new JsonObject();
        // a form that creates leaves out what the reader left empty, as it always did
        String problem = values(context, arr(form, "fields"), body, false);
        if (problem != null) return Result.error(problem).refresh(false);
        Answer answer = ask(viewer, "POST", str(form, "endpoint"), body);
        if (!answer.ok()) return Result.error(refusal(answer, t("action-failed"))).refresh(false);
        return Result.ok(t("action-completed-successfully")).refresh(true);
    }

    private Result bulk(ActionContext context, Viewer viewer, JsonObject spec) throws Exception {
        JsonObject bulk = obj(spec, "bulk");
        if (bulk == null) return gone();
        Answer answer = ask(viewer, "POST", str(bulk, "endpoint"), new JsonObject());
        if (!answer.ok()) return Result.error(refusal(answer, t("action-failed"))).refresh(false);
        return Result.ok(t("action-completed-successfully")).refresh(true);
    }

    /** A button's declared parameters: a constant as the page declared it, any other as the row held it. */
    private static void declared(JsonArray params, ActionContext context, JsonObject body) {
        for (JsonObject param : objects(params)) {
            String name = str(param, "param");
            if (name.isEmpty()) continue;
            List<String> from = strings(arr(param, "from"));
            if (from.size() == 1 && from.get(0).startsWith("=")) {
                body.addProperty(name, from.get(0).substring(1));
                continue;
            }
            Object held = context.input().get(BODY + name);
            if (held != null) body.add(name, json(held));
        }
    }

    /**
     * A form's fields into a request, as XCore's dashboard sends them: text trimmed, a switch as "true" or
     * "false", an item as its material, and an empty field as "" or not at all. Returns what is wrong, or null.
     */
    private String values(ActionContext context, JsonArray fields, JsonObject body, boolean sendEmpty) {
        for (JsonObject field : objects(fields)) {
            String key = str(field, "key");
            if (key.isEmpty()) continue;
            String type = str(field, "type");
            if (type.equals("toggle")) {
                body.addProperty(key, String.valueOf(context.bool(key)));
                continue;
            }
            String raw = context.string(key);
            String value = raw == null ? "" : type.equals("textarea") ? raw : raw.strip();
            if (value.isBlank()) {
                if (bool(field, "required")) return t("please-fill-in-all-required-fields");
                if (sendEmpty) body.addProperty(key, "");
                continue;
            }
            if (type.equals("number") && Double.isNaN(number(new JsonPrimitive(value)))) {
                return t("number-invalid", "field", t(str(field, "labelKey")));
            }
            if (type.equals("item")) value = itemValue(value);
            body.addProperty(key, value);
        }
        return null;
    }

    /** The name of a file a route hands over, from its Content-Disposition, else the route's last part. */
    private static String fileName(String disposition, String path) {
        String name = "";
        Matcher encoded = Pattern.compile("filename\\*\\s*=\\s*[\\w-]*'[^']*'([^;]+)", Pattern.CASE_INSENSITIVE).matcher(disposition);
        if (encoded.find()) {
            try {
                name = URLDecoder.decode(encoded.group(1).trim().replace("+", "%2B"), StandardCharsets.UTF_8);
            } catch (IllegalArgumentException unreadable) {
                name = "";
            }
        }
        if (name.isEmpty()) {
            Matcher plain = Pattern.compile("filename\\s*=\\s*(?:\"((?:[^\"\\\\]|\\\\.)*)\"|([^;]+))", Pattern.CASE_INSENSITIVE).matcher(disposition);
            if (plain.find()) name = plain.group(1) != null ? plain.group(1).replaceAll("\\\\(.)", "$1") : plain.group(2).trim();
        }
        if (name.isEmpty()) {
            String bare = path.split("\\?")[0];
            name = bare.substring(bare.lastIndexOf('/') + 1);
        }
        name = name.replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]", "_").strip();
        return name.isEmpty() ? "export" : name.length() > 120 ? name.substring(0, 120) : name;
    }

    // **************************************************************************
    // *                          Item suggestions                              *
    // **************************************************************************

    /** An item as the picker searches it: its id, its name, the name folded, and the id as words. */
    private record Indexed(String id, String name, String words, String plain) {}

    /** Lower case, accents off: "epee" finds "Épée en diamant". */
    private static String fold(String text) {
        return Normalizer.normalize(text, Normalizer.Form.NFD).replaceAll("\\p{M}", "").toLowerCase(Locale.ROOT);
    }

    /** The items, each with its name in the server's language, sorted by it: built again once the game's names arrive. */
    private List<Indexed> index() {
        JsonObject names = panel.minecraftNamesNow();
        List<Indexed> known = index;
        if (known != null && indexNamed == names.size()) return known;
        List<Indexed> built = new ArrayList<>();
        for (JsonObject item : objects(panel.itemList())) {
            String id = str(item, "id");
            if (!MATERIAL_ID.matcher(id).matches()) continue;
            String name = text(names.get(str(item, "key")));
            if (name.isEmpty()) name = materialName(id);
            built.add(new Indexed(id, name, fold(name), id.replace('_', ' ')));
        }
        Collator collator = Collator.getInstance(locale());
        built.sort(Comparator.comparing(Indexed::name, collator));
        index = Collections.unmodifiableList(built);
        indexNamed = names.size();
        return index;
    }

    /**
     * The items matching what was typed, best first, as XCore's picker finds them: every word typed is in the name
     * or in the id; a name that starts with it leads, then one with a word that does, then any other.
     */
    private List<Indexed> find(String query) {
        List<Indexed> all = index();
        List<String> tokens = new ArrayList<>();
        for (String token : fold(query).split("[\\s_]+")) if (!token.isEmpty()) tokens.add(token);
        if (tokens.isEmpty()) return all.subList(0, Math.min(ITEM_LIMIT, all.size()));
        List<Map.Entry<Integer, Indexed>> found = new ArrayList<>();
        for (Indexed item : all) {
            int rank = 0;
            for (String token : tokens) {
                int at = item.words().indexOf(token);
                if (at < 0 && !item.plain().contains(token)) {
                    rank = -1;
                    break;
                }
                rank += at == 0 ? 0 : at > 0 && " '’-".indexOf(item.words().charAt(at - 1)) >= 0 ? 1 : at > 0 ? 2 : 3;
            }
            if (rank >= 0) found.add(Map.entry(rank, item));
        }
        found.sort(Comparator.<Map.Entry<Integer, Indexed>>comparingInt(Map.Entry::getKey).thenComparingInt(entry -> entry.getValue().name().length()));
        List<Indexed> best = new ArrayList<>();
        for (Map.Entry<Integer, Indexed> entry : found) {
            if (best.size() >= ITEM_LIMIT) break;
            best.add(entry.getValue());
        }
        return best;
    }

    /** The suggestions of an item field: the items whose name or id holds what is typed, with their icon. */
    Result items(ActionContext context) {
        List<Map<String, String>> found = new ArrayList<>();
        for (Indexed item : find(context.string("search", ""))) {
            found.add(Map.of("value", item.id(), "label", item.name(), "icon", spriteOf(item.id())));
        }
        return Result.ok().data(found).refresh(false);
    }

    /** What an item field holds, as the plugin's route takes it: the material, in capitals. A name is looked up. */
    private String itemValue(String text) {
        String id = text.strip().toLowerCase(Locale.ROOT).replaceFirst("^minecraft:", "");
        if (MATERIAL_ID.matcher(id).matches() && Material.matchMaterial(id) != null) return id.toUpperCase(Locale.ROOT);
        String folded = fold(text.strip());
        for (Indexed item : index()) {
            if (item.words().equals(folded) || item.plain().equals(folded)) return item.id().toUpperCase(Locale.ROOT);
        }
        // the plugin refuses it in its own words
        return text.strip().toUpperCase(Locale.ROOT);
    }

    // **************************************************************************
    // *                           Pages of figures                             *
    // **************************************************************************

    private void stats(View view, Viewer viewer, Spot spot) throws Refused {
        JsonObject spec = spot.spec();
        String endpoint = str(spec, "endpoint");
        Sources sources = new Sources(viewer);
        List<Filter> filters = filters(viewer, spot, sources);
        Map<String, String> chosen = new LinkedHashMap<>();
        for (Filter filter : filters) if (!filter.value().isEmpty()) chosen.put(filter.param(), filter.value());
        String world = trimmed(viewer.param("world"));
        String self = bridge.pageIdOf(spot.module(), spot.path());

        // what the reader narrowed the page to: a currency, a shop, a period
        if (self != null) for (Filter filter : filters) choices(view, self, filter, chosen, world);
        pageButtons(view, spot, chosen, sources);

        Map<String, String> query = new LinkedHashMap<>();
        if (!world.isEmpty()) query.put("world", world);
        query.putAll(chosen);
        JsonObject data;
        try {
            Answer answer = ask(viewer, "GET", withQuery(endpoint, query), null);
            data = answer.ok() && answer.json() != null && answer.json().isJsonObject() ? answer.json().getAsJsonObject() : null;
        } catch (Refused refused) {
            throw refused;
        } catch (Exception failed) {
            data = null;
        }
        if (data == null) {
            view.notice(Tone.BAD, t(or(str(spec, "errorKey"), "failed-to-load-data")));
            return;
        }
        JsonObject answered = data;

        Set<String> shown = new HashSet<>();
        tiles(view, spec, answered, shown);

        // a chart, a list or the heat map is drawn from the page's answer or from its own route's, asked once
        Map<String, JsonElement> asked = new HashMap<>();
        Function<JsonObject, JsonElement> source = part -> {
            String own = str(part, "endpoint");
            if (own.isEmpty() || own.equals(endpoint)) return answered;
            return asked.computeIfAbsent(withQuery(own, chosen), url -> fetch(viewer, url));
        };

        List<JsonObject> charts = objects(arr(spec, "charts"));
        if (charts.isEmpty() && obj(spec, "chart") != null) charts = List.of(obj(spec, "chart"));
        for (JsonObject chart : charts) {
            JsonElement from = source.apply(chart);
            List<String> dataKeys = str(chart, "dataKey").isEmpty() ? List.of() : List.of(str(chart, "dataKey"));
            List<JsonObject> rows = from == null ? List.of() : rowsOf(from, dataKeys, List.of()).rows();
            String title = t(str(chart, "titleKey"));
            view.card(title, card -> {
                if (rows.isEmpty()) card.empty(t(or(str(chart, "emptyKey"), "no-chart-data-available")));
                else series(card, rows, str(chart, "labelField"), str(chart, "valueField"), (int) or0(number(chart.get("maxPoints"))), title);
            });
        }

        JsonObject heat = obj(spec, "heatmap");
        if (heat != null && self != null) heat(view, self, heat, source.apply(heat), chosen);

        List<JsonObject> lists = objects(arr(spec, "lists"));
        if (!lists.isEmpty()) {
            Consumer<View> drawn = into -> {
                for (JsonObject list : lists) {
                    JsonElement from = source.apply(list);
                    List<String> dataKeys = str(list, "dataKey").isEmpty() ? List.of() : List.of(str(list, "dataKey"));
                    List<JsonObject> rows = from == null ? List.of() : rowsOf(from, dataKeys, List.of()).rows();
                    into.card(t(str(list, "titleKey")), card -> {
                        if (rows.isEmpty()) card.empty(t(or(str(list, "emptyKey"), "no-data-found")));
                        else card.table(table -> rowsInto(table, new JsonObject(), rows, spot, List.of(), sources));
                    });
                }
            };
            if (lists.size() > 1) view.columns(2, drawn);
            else drawn.accept(view);
        }

        JsonObject toggles = obj(spec, "toggles");
        JsonObject details = obj(spec, "details");
        List<String> switches = new ArrayList<>();
        JsonObject switched = answered;
        if (toggles != null) {
            String from = str(toggles, "from");
            if (!from.isEmpty()) {
                shown.add(from);
                switched = Objects.requireNonNullElse(obj(answered, from), new JsonObject());
            }
            for (Map.Entry<String, JsonElement> entry : switched.entrySet()) if (isBoolean(entry.getValue())) switches.add(entry.getKey());
            shown.addAll(switches);
        }
        // a state outside the toggles reads here, as XCore's dashboard shows it
        List<String> rest = new ArrayList<>();
        if (details != null) {
            for (Map.Entry<String, JsonElement> entry : answered.entrySet()) {
                if (!shown.contains(entry.getKey()) && !isNull(entry.getValue()) && entry.getValue().isJsonPrimitive()) rest.add(entry.getKey());
            }
        }
        JsonObject states = switched;
        Consumer<View> grid = into -> {
            if (toggles != null) {
                into.card(t(str(toggles, "titleKey")), card -> {
                    if (switches.isEmpty()) {
                        card.empty(t(or(str(toggles, "emptyKey"), "no-data")));
                        return;
                    }
                    card.table(table -> {
                        for (String key : switches) {
                            boolean on = states.get(key).getAsBoolean();
                            table.row().text(fieldLabel(key)).badge(t(on ? "status-enabled" : "status-disabled"), on ? Tone.GOOD : Tone.NEUTRAL);
                        }
                    });
                });
            }
            if (details != null && !rest.isEmpty()) {
                into.card(t(str(details, "titleKey")), card -> card.table(table -> {
                    for (String key : rest) cell(table.row().text(fieldLabel(key)), key, answered.get(key));
                }));
            }
        };
        int parts = (toggles != null ? 1 : 0) + (details != null && !rest.isEmpty() ? 1 : 0);
        if (parts == 2) view.columns(2, grid);
        else if (parts == 1) grid.accept(view);
    }

    /** A filter of a page of figures, as a row of buttons: few choices, a currency or a period. */
    private void choices(View view, String self, Filter filter, Map<String, String> chosen, String world) {
        view.buttons(buttons -> {
            View.Button all = buttons.open(filter.placeholder(), self).tone(filter.value().isEmpty() ? Tone.ACCENT : Tone.NEUTRAL);
            keep(all, chosen, filter.param(), world);
            for (Map.Entry<String, String> option : filter.options().entrySet()) {
                View.Button button = buttons.open(option.getValue(), self).with(filter.param(), option.getKey())
                    .tone(option.getKey().equals(filter.value()) ? Tone.ACCENT : Tone.NEUTRAL);
                keep(button, chosen, filter.param(), world);
            }
        });
    }

    /** What else the reader picked, carried by a button that changes one choice. */
    private static void keep(View.Button button, Map<String, String> chosen, String changed, String world) {
        chosen.forEach((param, value) -> {
            if (!param.equals(changed)) button.with(param, value);
        });
        if (!world.isEmpty() && !"world".equals(changed)) button.with("world", world);
    }

    /** The figures of a page: one tile each, a crossed threshold in its colour. */
    private void tiles(View view, JsonObject spec, JsonObject data, Set<String> shown) {
        List<JsonObject> found = new ArrayList<>();
        List<JsonElement> values = new ArrayList<>();
        for (JsonObject tile : objects(arr(spec, "stats"))) {
            List<String> keys = strings(arr(tile, "keys"));
            JsonElement value = pick(data, keys);
            if (value == null) continue;
            shown.addAll(keys);
            found.add(tile);
            values.add(value);
        }
        if (found.isEmpty()) {
            view.empty(t(or(str(spec, "emptyKey"), "no-data")));
            return;
        }
        view.stats(stats -> {
            for (int i = 0; i < found.size(); i++) {
                JsonObject tile = found.get(i);
                JsonElement value = values.get(i);
                String label = t(str(tile, "labelKey"));
                if (!isNumber(value)) {
                    stats.add(label, text(value));
                    continue;
                }
                double number = value.getAsDouble();
                String format = str(tile, "format");
                View.Stat stat = format.equals("megabytes")
                    ? stats.add(label, bytes(number))
                    : stats.add(label, number).decimals(format.equals("decimal") ? 1 : whole(number) ? 0 : format.equals("number") ? 2 : 1);
                Tone alert = alert(tile, number);
                if (alert != null) stat.tone(alert);
            }
        });
    }

    /** The colour of the tightest threshold a figure is under, or null. */
    private static Tone alert(JsonObject tile, double value) {
        JsonObject tightest = null;
        for (JsonObject bound : objects(arr(tile, "thresholds"))) {
            double below = or0(number(bound.get("below")));
            if (value < below && (tightest == null || below < number(tightest.get("below")))) tightest = bound;
        }
        return tightest == null ? null : toneOf(str(tightest, "color"));
    }

    /**
     * A series: a line through time when each point is a moment, bars otherwise. A series sent newest first is
     * turned round, and more points than asked for are thinned out evenly.
     */
    private void series(View view, List<JsonObject> rows, String labelField, String valueField, int maxPoints, String title) {
        List<JsonObject> points = rows;
        if (maxPoints > 0 && rows.size() > maxPoints) {
            int step = (int) Math.ceil(rows.size() / (double) maxPoints);
            points = new ArrayList<>();
            for (int i = 0; i < rows.size(); i += step) points.add(rows.get(i));
        }
        List<JsonElement> labels = new ArrayList<>();
        List<Double> values = new ArrayList<>();
        List<Long> moments = new ArrayList<>();
        boolean temporal = !points.isEmpty();
        for (JsonObject point : points) {
            JsonElement label = point.get(labelField);
            // a moment sent as text, "1764187200000", is the number it reads as
            if (isString(label) && DIGITS.matcher(label.getAsString()).matches()) label = new JsonPrimitive(Long.parseLong(label.getAsString()));
            labels.add(label);
            values.add(or0(number(point.get(valueField))));
            Long moment = moment(label);
            if (moment == null) temporal = false;
            moments.add(moment);
        }
        if (temporal && moments.size() > 1 && moments.get(0) > moments.get(moments.size() - 1)) {
            Collections.reverse(labels);
            Collections.reverse(values);
            Collections.reverse(moments);
        }
        boolean whole = values.stream().allMatch(PrismPages::whole);
        boolean positive = values.stream().allMatch(value -> value >= 0);
        if (temporal && moments.size() < 2) {
            // one reading is no curve: it reads as a bar, under its date
            java.time.format.DateTimeFormatter format = java.time.format.DateTimeFormatter
                .ofLocalizedDateTime(java.time.format.FormatStyle.MEDIUM, java.time.format.FormatStyle.SHORT)
                .withLocale(locale()).withZone(ZoneId.systemDefault());
            view.bars(bars -> {
                for (int i = 0; i < moments.size(); i++) bars.add(format.format(Instant.ofEpochMilli(moments.get(i))), values.get(i));
                bars.decimals(whole ? 0 : 2);
            });
            return;
        }
        if (temporal) {
            view.chart(chart -> {
                chart.times(moments).series(title, Tone.ACCENT, values).decimals(whole ? 0 : 2);
                if (positive) chart.min(0);
            });
            return;
        }
        view.bars(bars -> {
            for (int i = 0; i < labels.size(); i++) bars.add(or(text(labels.get(i)), "—"), values.get(i));
            bars.decimals(whole ? 0 : 2);
        });
    }

    /**
     * A heat map, which Prism has no drawing of: its heaviest cells as bars, and the worlds it can show as
     * buttons, the one shown lit.
     */
    private void heat(View view, String self, JsonObject heat, JsonElement source, Map<String, String> chosen) {
        List<String> dataKeys = str(heat, "dataKey").isEmpty() ? List.of() : List.of(str(heat, "dataKey"));
        List<JsonObject> rows = source == null ? List.of() : rowsOf(source, dataKeys, List.of()).rows();
        JsonObject answer = source != null && source.isJsonObject() ? source.getAsJsonObject() : null;
        List<String> worlds = strings(arr(answer, "worlds"));
        String current = str(answer, "world");
        String xField = str(heat, "xField");
        String zField = str(heat, "zField");
        String valueField = str(heat, "valueField");
        String worldKey = rows.stream().anyMatch(row -> isString(row.get("world"))) ? "world"
            : rows.stream().anyMatch(row -> isString(row.get("world_name"))) ? "world_name" : null;
        view.card(t(str(heat, "titleKey")), card -> {
            if (worlds.size() > 1) {
                card.buttons(buttons -> {
                    for (String world : worlds) {
                        View.Button button = buttons.open(world, self).with("world", world).tone(world.equals(current) ? Tone.ACCENT : Tone.NEUTRAL);
                        chosen.forEach(button::with);
                    }
                });
            }
            if (rows.isEmpty()) {
                card.empty(t(or(str(heat, "emptyKey"), "no-chart-data-available")));
                return;
            }
            List<JsonObject> heaviest = new ArrayList<>(rows);
            heaviest.sort(Comparator.comparingDouble((JsonObject row) -> or0(number(row.get(valueField)))).reversed());
            List<JsonObject> top = heaviest.subList(0, Math.min(HEAT_CELLS, heaviest.size()));
            boolean whole = top.stream().allMatch(row -> whole(or0(number(row.get(valueField)))));
            card.bars(bars -> {
                for (JsonObject row : top) {
                    String where = fieldLabel(xField) + " " + text(row.get(xField)) + " · " + fieldLabel(zField) + " " + text(row.get(zField));
                    if (worldKey != null && worlds.size() <= 1) where = text(row.get(worldKey)) + " · " + where;
                    bars.add(where, or0(number(row.get(valueField))));
                }
                bars.decimals(whole ? 0 : 1);
            });
        });
    }

    /** The page a row's chart button opens: the series its route answers, under what the row is about. */
    void chart(View view, Viewer viewer) {
        String module = trimmed(viewer.param("xm"));
        String path = trimmed(viewer.param("xp"));
        Opened opened = open(viewer, module, path);
        if (opened.refused()) {
            view.notice(Tone.WARN, PrismBridge.refusal(viewer));
            return;
        }
        JsonObject action = opened.spot() == null ? null : find(arr(opened.spot().spec(), "actions"), trimmed(viewer.param("xk")));
        if (action == null || !"chart".equals(str(action, "kind"))) {
            view.notice(Tone.WARN, t("no-access-hint"));
            return;
        }
        String label = t(str(action, "labelKey"));
        String[] heading = heading(action, label, trimmed(viewer.param("xt")));
        view.title(heading[0]);
        if (!heading[1].isEmpty()) view.subtitle(heading[1]);
        String back = bridge.pageIdOf(module, path);
        if (back != null) view.buttons(buttons -> icon(buttons.open(bridge.pageTitleOf(back), back), "arrowLeft"));
        Map<String, String> query = new LinkedHashMap<>();
        for (JsonObject param : objects(arr(action, "body"))) {
            String name = str(param, "param");
            List<String> from = strings(arr(param, "from"));
            if (from.size() == 1 && from.get(0).startsWith("=")) query.put(name, from.get(0).substring(1));
            else query.put(name, trimmed(viewer.param("q." + name)));
        }
        JsonElement data = fetch(viewer, withQuery(str(action, "endpoint"), query));
        if (data == null) {
            view.notice(Tone.BAD, t("failed-to-load-data"));
            return;
        }
        List<JsonObject> rows = rowsOf(data, List.of(), List.of()).rows();
        JsonObject conf = Objects.requireNonNullElse(obj(action, "chart"), new JsonObject());
        if (rows.isEmpty()) view.empty(t("no-chart-data-available"));
        else view.card(label, card -> series(card, rows, str(conf, "labelField"), str(conf, "valueField"), 0, label));
    }
}
