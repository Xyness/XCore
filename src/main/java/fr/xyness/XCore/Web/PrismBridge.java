package fr.xyness.XCore.Web;

import fr.xyness.XCore.XCore;
import io.prismmc.prism.dashboard.Action;
import io.prismmc.prism.dashboard.ActionContext;
import io.prismmc.prism.dashboard.Dashboard;
import io.prismmc.prism.dashboard.Execution;
import io.prismmc.prism.dashboard.Extension;
import io.prismmc.prism.dashboard.Result;
import io.prismmc.prism.dashboard.View;
import io.prismmc.prism.dashboard.Viewer;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

/**
 * XCore's dashboard inside Prism's: on a Prism server, each plugin with dashboard pages gets an entry of
 * its own in Prism's sidebar. Nothing changes for the plugins: their pages and routes are the ones XCore's
 * dashboard serves.
 *
 * <p>Since 2.3, on a Prism whose dashboard API is 1.3 or later, Prism draws the tables and the pages of
 * figures itself, with its own blocks ({@link PrismPages}). The configuration editors and XShop's grid,
 * and every page on an older Prism, are XCore's own, drawn by XCore's scripts in a frame of Prism's
 * dashboard (2.2). The frame reaches XCore through two actions: {@code xcore} for what only reads, kept out
 * of Prism's console, and {@code xcore-edit} for what changes something. The request it would have sent to
 * XCore's dashboard is sent to it here, on this machine, with a session XCore opens for the person reading
 * Prism's dashboard.</p>
 *
 * <p>Either way a player's XCore permissions apply, as in XCore's own dashboard; Prism's console, which is
 * no player, may do what an operator may. Prism shows these pages only to those who may manage the server.</p>
 *
 * <p>This class and {@link PrismPages} are the only ones of XCore that name Prism's API: they are loaded
 * on Prism alone, once XCore checked by name that the API is there.</p>
 */
public final class PrismBridge {

    private static final Set<String> METHODS = Set.of("GET", "POST", "PUT", "DELETE");
    /** A permission no plugin declares nor anyone is given: only a session that holds them all holds it. */
    private static final String UNDECLARED = "xcore.prism.undeclared." + Long.toHexString(new java.security.SecureRandom().nextLong());
    /** A new session now and then, well before one runs out (a player's permissions are read again meanwhile). */
    private static final long SESSION_REUSE_MS = 6 * 3_600_000L;

    private final XCore core;
    private final WebPanel panel;
    private final Path assets;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final Map<String, Extension> extensions = new ConcurrentHashMap<>();
    private final Map<String, String[]> sessions = new ConcurrentHashMap<>();
    /** Prism's page ids (lower case, 32 characters at most) and the module and page of XCore each one shows. */
    private final Map<String, String[]> pages = new ConcurrentHashMap<>();
    /** The title each of those pages has in Prism's sidebar. */
    private final Map<String, String> titles = new ConcurrentHashMap<>();
    /** What draws the tables and the figures, on a Prism that has the blocks for them; null on an older one. */
    private final PrismPages drawn;

    public PrismBridge(XCore core, WebPanel panel) {
        this.core = core;
        this.panel = panel;
        this.assets = core.getDataFolder().toPath().resolve("web");
        this.drawn = drawsPages() ? new PrismPages(core, panel, this) : null;
    }

    /**
     * Whether this Prism's dashboard draws what XCore's pages need: paged tables, dialogs with their own heading,
     * files made on demand (its API 1.3). Asked of the API the server runs, not of the one XCore was built with.
     */
    private static boolean drawsPages() {
        try {
            View.Table.class.getMethod("paging", int.class, int.class);
            View.Form.class.getMethod("title", String.class);
            View.Field.class.getMethod("search", String.class);
            for (java.lang.reflect.Method method : Extension.class.getMethods()) {
                if (method.getName().equals("files")) return true;
            }
            return false;
        } catch (NoSuchMethodException | LinkageError older) {
            return false;
        }
    }

    /** Puts every module in Prism's dashboard now, and again each time one comes or goes. */
    public void start() {
        panel.onModulesChanged(this::sync);
        sync();
    }

    /** Takes XCore's entries out of Prism's dashboard. */
    public void stop() {
        panel.onModulesChanged(null);
        for (Extension extension : extensions.values()) {
            try {
                extension.unregister();
            } catch (Throwable ignored) {
                // Its plugin is already gone, and Prism took the entry out with it.
            }
        }
        extensions.clear();
        for (String[] session : sessions.values()) panel.closeBridgeSession(session[0]);
        sessions.clear();
    }

    /** One entry a plugin, with the pages of every module it registered, drawn again from scratch. */
    private synchronized void sync() {
        Map<Plugin, List<WebModule>> byOwner = new LinkedHashMap<>();
        for (WebModule module : panel.getModules()) {
            Plugin owner = Bukkit.getPluginManager().getPlugin(module.getName());
            if (owner == null || !owner.isEnabled() && owner != core) owner = core;
            byOwner.computeIfAbsent(owner, ignored -> new ArrayList<>()).add(module);
        }
        for (Map.Entry<String, Extension> entry : new ArrayList<>(extensions.entrySet())) {
            try {
                entry.getValue().unregister();
            } catch (Throwable ignored) {
                // Already taken down with its plugin.
            }
            extensions.remove(entry.getKey());
        }
        pages.clear();
        titles.clear();
        for (Map.Entry<Plugin, List<WebModule>> entry : byOwner.entrySet()) {
            try {
                extensions.put(entry.getKey().getName(), register(entry.getKey(), entry.getValue()));
            } catch (Throwable failed) {
                core.logger().sendWarning("Could not put " + entry.getKey().getName() + " in Prism's dashboard: " + failed.getMessage());
            }
        }
    }

    private Extension register(Plugin owner, List<WebModule> modules) {
        WebModule first = modules.get(0);
        Extension extension = Dashboard.extension(owner)
            .title(owner == core && modules.size() == 1 ? first.getName() : owner.getName())
            .icon(icon(first.getIcon()))
            .assets(assets);
        try {
            extension.group("XCore"); // under one heading in Prism's sidebar, from Prism's dashboard API 1.2.0
        } catch (NoSuchMethodError | AbstractMethodError olderPrism) {
            // listed with the other extensions
        }
        // the actions the buttons of drawn pages send, named after what each does
        Set<String> actions = new LinkedHashSet<>();
        for (WebModule module : modules) {
            for (WebPage page : module.getPages()) {
                String id = pageId(module.getName(), page.path());
                pages.put(id, new String[]{module.getName(), page.path()});
                String title = panel.dashboardString(page.name());
                String shown = modules.size() > 1 ? module.getName() + " · " + title : title;
                titles.put(id, shown);
                com.google.gson.JsonObject spec = page.spec() == null ? null : page.spec().toJson();
                String type = spec == null || !spec.has("type") ? "" : spec.get("type").getAsString();
                if (drawn != null && (type.equals("table") || type.equals("stats"))) {
                    String name = module.getName();
                    String path = page.path();
                    extension.page(id, setup -> {
                        setup.title(shown).on(Execution.ASYNC).render((view, viewer) -> drawn.render(view, viewer, name, path));
                        // figures move: a page of them is drawn again while someone reads it
                        if (type.equals("stats")) setup.refreshEvery(Duration.ofSeconds(30));
                    });
                    actions.addAll(PrismPages.actionIds(spec));
                } else {
                    extension.page(id, setup -> setup.title(shown).view("prism.html"));
                }
            }
        }
        if (drawn != null) {
            extension.files(PrismPages.SPRITES, drawn::sprite);
            extension.page(PrismPages.CHART_PAGE, setup -> setup.title(owner.getName()).hidden().on(Execution.ASYNC).render(drawn::chart));
            for (String action : actions) extension.action(action, drawn::act).on(Execution.ASYNC);
            extension.action(PrismPages.ITEMS, drawn::items).on(Execution.ASYNC).log(false);
        }
        Action reads = extension.action("xcore", context -> call(context, false)).on(Execution.ASYNC);
        // what only reads stays out of Prism's console: a page of XCore's asks for a dozen things as it opens
        if (drawn != null) reads.log(false);
        extension.action("xcore-edit", context -> call(context, true)).on(Execution.ASYNC);
        return extension;
    }

    /** A page id Prism takes ([a-z0-9][a-z0-9_-]{0,31}), the same for the same page at each start. */
    private String pageId(String module, String path) {
        String base = (module + "-" + path).toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_-]", "-");
        if (base.isEmpty() || !Character.isLetterOrDigit(base.charAt(0))) base = "p" + base;
        String id = base.length() > 32 ? base.substring(0, 25) + "-" + Integer.toHexString((module + "/" + path).hashCode() & 0xFFFFFF) : base;
        String[] taken = pages.get(id);
        if (taken != null && !(taken[0].equals(module) && taken[1].equals(path))) {
            id = id.substring(0, Math.min(id.length(), 24)) + "-" + Integer.toHexString((module + "/" + path).hashCode() & 0x7FFFFFF);
        }
        return id;
    }

    /** XCore's icon names, as Prism's dashboard draws them. */
    private static String icon(String xcore) {
        String name = xcore == null ? "" : xcore.toLowerCase(Locale.ROOT);
        if (name.contains("shop") || name.contains("store") || name.contains("cart") || name.contains("bag")) return "cart";
        if (name.contains("ban") || name.contains("shield") || name.contains("gavel") && name.contains("ban")) return "shield";
        if (name.contains("lock") || name.contains("key") || name.contains("login")) return "lock";
        if (name.contains("zap") || name.contains("bolt") || name.contains("gauge") || name.contains("activity")) return "bolt";
        if (name.contains("coin") || name.contains("dollar") || name.contains("wallet") || name.contains("bank") || name.contains("gavel") || name.contains("auction")) return "coin";
        return "plug";
    }

    /** The id of the page that shows a module's page, or null. */
    String pageIdOf(String module, String path) {
        for (Map.Entry<String, String[]> entry : pages.entrySet()) {
            if (entry.getValue()[0].equalsIgnoreCase(module) && entry.getValue()[1].equals(path)) return entry.getKey();
        }
        return null;
    }

    /** The title a page has in Prism's sidebar. */
    String pageTitleOf(String id) {
        return titles.getOrDefault(id, id);
    }

    /**
     * The frame's actions: one request of XCore's scripts, sent to XCore's own dashboard on this machine.
     * {@code xcore} takes what only reads, {@code xcore-edit} what changes something, so each is logged or not.
     */
    private Result call(ActionContext context, boolean edits) {
        String method = context.string("method", "GET").toUpperCase(Locale.ROOT);
        String path = context.string("path", "");
        if (edits == method.equals("GET")) {
            return Result.error("Not a request this action sends").refresh(false);
        }
        if (path.equals("/xcore/page")) {
            // the frame asks which of XCore's pages it shows, and how the others are named in Prism
            String[] shown = pages.get(context.page());
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("module", shown == null ? "" : shown[0]);
            data.put("page", shown == null ? "" : shown[1]);
            Map<String, String> ids = new LinkedHashMap<>();
            pages.forEach((id, where) -> ids.put(where[0].toLowerCase(Locale.ROOT) + "/" + where[1], id));
            data.put("ids", ids);
            return Result.ok().data(data).refresh(false);
        }
        if (!METHODS.contains(method) || !path.startsWith("/api/") || path.contains("..") || path.contains("\\") || path.contains("//")) {
            return Result.error("Not a request XCore's pages make").refresh(false);
        }
        try {
            String body = context.string("body", "");
            String token = session(context.viewer(), false);
            if (token == null) return Result.error(refusal(context.viewer())).refresh(false);
            HttpResponse<byte[]> response = send(token, method, path, body);
            if (response.statusCode() == 401) {
                // The session ran out or was revoked: a new one, once.
                token = session(context.viewer(), true);
                if (token == null) return Result.error(refusal(context.viewer())).refresh(false);
                response = send(token, method, path, body);
            }
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("status", response.statusCode());
            String type = response.headers().firstValue("Content-Type").orElse("");
            data.put("type", type);
            response.headers().firstValue("Content-Disposition").ifPresent(value -> data.put("disposition", value));
            if (type.contains("json") || type.startsWith("text/")) {
                data.put("body", new String(response.body(), StandardCharsets.UTF_8));
            } else {
                data.put("base64", Base64.getEncoder().encodeToString(response.body()));
            }
            return Result.ok().data(data).refresh(false);
        } catch (Exception failed) {
            return Result.error("XCore's dashboard did not answer: " + failed.getMessage()).refresh(false);
        }
    }

    /** What someone Prism lets in, but whom XCore's permissions keep out of its dashboard, is told. */
    static String refusal(Viewer viewer) {
        return "fr".equals(viewer.language())
            ? "Les pages de XCore demandent la permission " + WebPanel.LOGIN_PERMISSION + "."
            : "XCore's pages need the " + WebPanel.LOGIN_PERMISSION + " permission.";
    }

    HttpResponse<byte[]> send(String token, String method, String path, String body) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(panel.localUrl() + path))
            .timeout(Duration.ofSeconds(30))
            .header("Authorization", "Bearer " + token)
            .header(WebPanel.BRIDGE_HEADER, panel.bridgeSecret());
        if (method.equals("GET") || method.equals("DELETE")) {
            request.method(method, HttpRequest.BodyPublishers.noBody());
        } else {
            request.header("Content-Type", "application/json").method(method, HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
        }
        return http.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
    }

    /**
     * XCore's session for the person reading Prism's dashboard, by their name: opened once, reused for hours, or
     * {@code null} when XCore's permissions keep them out.
     */
    String session(Viewer viewer, boolean fresh) {
        String name = viewer.name();
        boolean console = console(viewer);
        // The exact name: "admin" is not "Admin", and lower-cased, one was served the other's session for hours.
        String key = console ? "\u0000console" : name;
        long now = System.currentTimeMillis();
        String[] known = sessions.get(key);
        if (!fresh && known != null && now - Long.parseLong(known[1]) < SESSION_REUSE_MS) {
            return known[0];
        }
        // Prism's console is no player: it may do what an operator may. A player has their own permissions, read
        // again while they play, as in XCore's dashboard.
        String token = panel.createBridgeSession(console ? null : idOf(name), name);
        if (known != null) panel.closeBridgeSession(known[0]);
        if (token == null) {
            sessions.remove(key);
            return null;
        }
        sessions.put(key, new String[]{token, String.valueOf(now)});
        return token;
    }

    /**
     * Whether Prism's console reads the dashboard: a session named so that holds every permission, as Prism gives
     * its console's. A player who took that name holds no permission nobody declared, unless they are an operator,
     * who may do what the console may anyway.
     */
    private static boolean console(Viewer viewer) {
        return viewer.name().equalsIgnoreCase("CONSOLE") && viewer.may(UNDECLARED);
    }

    @SuppressWarnings("deprecation")
    private static UUID idOf(String name) {
        // Both lookups ignore case: only a player whose name is written exactly so is this viewer.
        Player online = Bukkit.getPlayerExact(name);
        if (online != null && name.equals(online.getName())) return online.getUniqueId();
        OfflinePlayer cached = Bukkit.getOfflinePlayerIfCached(name);
        if (cached != null && name.equals(cached.getName())) return cached.getUniqueId();
        return UUID.nameUUIDFromBytes(("OfflinePlayer:" + name).getBytes(StandardCharsets.UTF_8));
    }
}
