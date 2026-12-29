package fr.xyness.XCore.Web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import org.bukkit.entity.Player;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.sqlite.SQLiteDataSource;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.zaxxer.hikari.HikariDataSource;

import fr.xyness.XCore.XCore;
import fr.xyness.XCore.API.XCoreApi;
import fr.xyness.XCore.API.XCoreApiProvider;
import fr.xyness.XCore.Testing.Fakes;
import fr.xyness.XCore.Utils.SchedulerAdapter;

/**
 * The dashboard over HTTP, on a free port, with a stand-in module: who may read and change what
 * (the permission engine, M19, F20), login links and logout (M18), unknown routes (F19), the
 * players search (F25) and Prism's sessions read on the player's thread (F21).
 */
class WebPanelAccessTest {

    @TempDir
    Path folder;

    private ExecutorService executor;
    private XCore main;
    private WebPanel panel;
    private int port;
    private final HttpClient http = HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY).build();

    /** The permissions each stand-in player holds. */
    private final java.util.Map<UUID, Set<String>> granted = new ConcurrentHashMap<>();
    /** The threads hasPermission was called from. */
    private final List<String> permissionThreads = new CopyOnWriteArrayList<>();

    /** A module with a declared read, a declared action, a declared route and an undeclared one. */
    static final class TestModule implements WebModule {
        @Override public String getName() { return "Testmod"; }
        @Override public String getIcon() { return "box"; }
        @Override public List<WebPage> getPages() {
            return List.of(new WebPage("list", "list", "box",
                    WebPageSpec.table("/api/testmod/list").readPermission("testmod.read")
                            .actions(WebPageSpec.action("ban", "/api/testmod/ban").permission("testmod.ban"))));
        }
        @Override public List<WebRoute> getRoutePermissions() {
            return List.of(WebRoute.of("/api/testmod/player/*").requires("testmod.lookup"));
        }
        @Override public void registerRoutes(HttpServer server, String basePath) {
            for (String path : List.of("/list", "/ban", "/player/", "/raw")) {
                server.createContext(basePath + path, WebPanelAccessTest::answerOk);
            }
        }
    }

    private static void answerOk(HttpExchange exchange) throws IOException {
        byte[] body = "{\"ok\":true}".getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(200, body.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(body);
        }
    }

    @BeforeEach
    void setUp() throws Exception {
        // The panel warms its Minecraft assets from a mirror in the background: no request leaves
        // a test run.
        System.setProperty("https.proxyHost", "127.0.0.1");
        System.setProperty("https.proxyPort", "9");

        var server = Fakes.bukkit();
        when(server.isPrimaryThread()).thenReturn(false);
        when(server.getPlayer(any(UUID.class))).thenAnswer(invocation -> player(invocation.getArgument(0)));
        when(server.getOfflinePlayer(any(UUID.class))).thenReturn(mock(org.bukkit.OfflinePlayer.class));

        SQLiteDataSource sqlite = Fakes.sqlite(folder.resolve("web.db"));
        Fakes.exec(sqlite,
                "CREATE TABLE players (server_uuid TEXT, player_name TEXT, mojang_uuid TEXT, created_at TEXT)",
                "INSERT INTO players VALUES ('u1', 'Mr_Bean', '', '2026-01-01 00:00:00')",
                "INSERT INTO players VALUES ('u2', 'MrXBean', '', '2026-01-02 00:00:00')",
                "INSERT INTO players VALUES ('u3', 'Bob', '', '2026-01-03 00:00:00')");
        HikariDataSource pool = Fakes.pool(sqlite);
        executor = Executors.newFixedThreadPool(2);
        main = Fakes.plugin(Fakes.yaml(""), pool, executor);
        File data = folder.resolve("XCore").toFile();
        data.mkdirs();
        when(main.getDataFolder()).thenReturn(data);
        when(main.getLanguage()).thenReturn("en");
        when(main.isEnabled()).thenReturn(true);
        fr.xyness.XCore.Extension.ExtensionRegistry extensions = mock(fr.xyness.XCore.Extension.ExtensionRegistry.class);
        when(extensions.find(anyString())).thenReturn(java.util.Optional.empty());
        when(extensions.all()).thenReturn(List.of());
        when(main.extensions()).thenReturn(extensions);
        XCoreApi api = mock(XCoreApi.class);
        when(api.getDataSource()).thenReturn(pool);
        XCoreApiProvider.unregister();
        XCoreApiProvider.register(api);

        try (ServerSocket socket = new ServerSocket(0)) {
            port = socket.getLocalPort();
        }
        panel = new WebPanel(main, data, port, false, "", "127.0.0.1");
        panel.start();
        panel.registerModule(new TestModule());
    }

    @AfterEach
    void tearDown() {
        panel.stop();
        executor.shutdownNow();
        XCoreApiProvider.unregister();
    }

    /** A connected player holding the permissions given for them. */
    private Player player(UUID id) {
        Set<String> nodes = granted.get(id);
        if (nodes == null) return null;
        Player player = mock(Player.class);
        when(player.getUniqueId()).thenReturn(id);
        when(player.getName()).thenReturn("P" + id.toString().substring(32));
        when(player.isOnline()).thenReturn(true);
        when(player.hasPermission(anyString())).thenAnswer(invocation -> {
            permissionThreads.add(Thread.currentThread().getName());
            return nodes.contains((String) invocation.getArgument(0));
        });
        return player;
    }

    /** A session for a new player holding these permissions. */
    private String session(String... nodes) {
        UUID id = UUID.randomUUID();
        granted.put(id, Set.of(nodes));
        return panel.createSession(id, "P" + id.toString().substring(32));
    }

    private HttpResponse<String> send(String method, String path, String token, String body) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        if (token != null) request.header("Authorization", "Bearer " + token);
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> get(String path, String token) throws Exception {
        return send("GET", path, token, null);
    }

    private static String missing(HttpResponse<String> response) {
        return JsonParser.parseString(response.body()).getAsJsonObject().get("permission").getAsString();
    }

    private static final String LOGIN = "xcore.dashboard";
    private static final String MODULE = "xcore.dashboard.testmod";

    @Test
    void aRequestWithoutAValidSessionIsRefused() throws Exception {
        assertEquals(401, get("/api/testmod/list", null).statusCode());
        assertEquals(401, get("/api/testmod/list", "not-a-token").statusCode());
        assertEquals(401, get("/api/testmod/list", session(MODULE, "testmod.read")).statusCode(),
                "no xcore.dashboard: the session is not live");
    }

    @Test
    void readingNeedsTheModuleAndWhatThePageDeclared() throws Exception {
        HttpResponse<String> noModule = get("/api/testmod/list", session(LOGIN));
        assertEquals(403, noModule.statusCode());
        assertEquals(MODULE, missing(noModule));

        HttpResponse<String> noRead = get("/api/testmod/list", session(LOGIN, MODULE));
        assertEquals(403, noRead.statusCode());
        assertEquals("testmod.read", missing(noRead));
        assertEquals(403, get("/api/testmod/list/", session(LOGIN, MODULE)).statusCode(),
                "a trailing slash asks for the same");

        assertEquals(200, get("/api/testmod/list", session(LOGIN, MODULE, "testmod.read")).statusCode());
    }

    @Test
    void aDeclaredActionNeedsItsPermissionWhateverTheMethod() throws Exception {
        String reader = session(LOGIN, MODULE, "testmod.read");
        HttpResponse<String> post = send("POST", "/api/testmod/ban", reader, "{}");
        assertEquals(403, post.statusCode());
        assertEquals("testmod.ban", missing(post));
        assertEquals(403, get("/api/testmod/ban", reader).statusCode(), "a GET is no way around it");

        String banner = session(LOGIN, MODULE, "testmod.ban");
        assertEquals(200, send("POST", "/api/testmod/ban", banner, "{}").statusCode(),
                "the declared permission is enough, .manage is not asked");
    }

    @Test
    void anUndeclaredChangeNeedsManage() throws Exception {
        String member = session(LOGIN, MODULE);
        assertEquals(200, get("/api/testmod/raw", member).statusCode());
        HttpResponse<String> post = send("POST", "/api/testmod/raw", member, "{}");
        assertEquals(403, post.statusCode());
        assertEquals(WebPanel.managePermission("Testmod"), missing(post));
        assertEquals(200, send("POST", "/api/testmod/raw", session(LOGIN, MODULE, MODULE + ".manage"), "{}").statusCode());
    }

    @Test
    void aDeclaredRouteMatchesOneSegmentPerStar() throws Exception {
        HttpResponse<String> refused = get("/api/testmod/player/Bob", session(LOGIN, MODULE));
        assertEquals(403, refused.statusCode());
        assertEquals("testmod.lookup", missing(refused));
        assertEquals(200, get("/api/testmod/player/Bob", session(LOGIN, MODULE, "testmod.lookup")).statusCode());
        assertEquals(403, get("/api/testmod/player/Bob/alts", session(LOGIN, MODULE)).statusCode(),
                "a longer path served by the same route asks for what the route serves");
    }

    @Test
    void thePagesListLeavesOutWhatAReaderCannotUse() throws Exception {
        String reader = session(LOGIN, MODULE, "testmod.read");
        String readerModules = get("/api/modules", reader).body();
        assertTrue(readerModules.contains("/api/testmod/list"));
        assertFalse(readerModules.contains("/api/testmod/ban"), "no button that would only be refused");

        String full = get("/api/modules", session(LOGIN, MODULE, "testmod.read", "testmod.ban")).body();
        assertTrue(full.contains("/api/testmod/ban"));

        String outsider = get("/api/modules", session(LOGIN)).body();
        assertFalse(outsider.contains("Testmod"), "a module the reader may not open is not listed");
    }

    @Test
    void logoutClosesTheSessionAndALoginLinkWorksOnce() throws Exception {
        String token = session(LOGIN, MODULE);
        assertEquals(200, get("/api/testmod/raw", token).statusCode());
        assertEquals(200, send("POST", "/api/auth/logout", token, "").statusCode());
        assertEquals(401, get("/api/testmod/raw", token).statusCode());

        UUID id = UUID.randomUUID();
        granted.put(id, Set.of(LOGIN, MODULE));
        String code = panel.createLoginCode(id, "Linker");
        HttpResponse<String> first = send("POST", "/api/auth/link", null, "{\"code\":\"" + code + "\"}");
        assertEquals(200, first.statusCode());
        String linked = JsonParser.parseString(first.body()).getAsJsonObject().get("token").getAsString();
        assertEquals(200, get("/api/testmod/raw", linked).statusCode());
        assertEquals(401, send("POST", "/api/auth/link", null, "{\"code\":\"" + code + "\"}").statusCode(),
                "a code opens one session");
    }

    @Test
    void anUnknownApiRouteIsA404() throws Exception {
        HttpResponse<String> response = get("/api/nope", session(LOGIN));
        assertEquals(404, response.statusCode());
        assertTrue(response.headers().firstValue("Content-Type").orElse("").contains("json"));
    }

    @Test
    void theSearchTakesWildcardsLiterally() throws Exception {
        String token = session(LOGIN, WebPanel.PLAYERS_PERMISSION);
        JsonObject found = JsonParser.parseString(get("/api/players?search=Mr_&page=1", token).body()).getAsJsonObject();
        assertEquals(1, found.get("total").getAsInt());
        assertEquals("Mr_Bean", found.getAsJsonArray("players").get(0).getAsJsonObject().get("player_name").getAsString());
        JsonObject inside = JsonParser.parseString(get("/api/players?search=ob&page=1", token).body()).getAsJsonObject();
        assertEquals(1, inside.get("total").getAsInt(), "still a 'contains' search");
        assertEquals(403, get("/api/players", session(LOGIN)).statusCode());
    }

    @Test
    void prismSessionsReadPermissionsOnThePlayersThread() throws Exception {
        UUID id = UUID.randomUUID();
        granted.put(id, Set.of(LOGIN, MODULE));
        SchedulerAdapter scheduler = main.schedulerAdapter();
        doAnswer(invocation -> {
            Thread thread = new Thread((Runnable) invocation.getArgument(1), "player-thread");
            thread.start();
            return null;
        }).when(scheduler).runEntityTask(any(Player.class), any(Runnable.class));

        permissionThreads.clear();
        String token = panel.createBridgeSession(id, "Steve");
        assertNotNull(token);
        assertFalse(permissionThreads.isEmpty());
        assertTrue(permissionThreads.stream().allMatch("player-thread"::equals), "read on the player's thread only");
        assertEquals(200, get("/api/testmod/raw", token).statusCode());
    }

    @Test
    void prismSessionsFallBackOnTheLastReadingWhenThePlayersThreadDoesNotAnswer() throws Exception {
        UUID id = UUID.randomUUID();
        granted.put(id, Set.of(LOGIN, MODULE));
        // An earlier reading, made in game.
        panel.createSession(id, "Steve");
        // The player's thread never runs the task now.
        SchedulerAdapter scheduler = main.schedulerAdapter();
        doAnswer(invocation -> null).when(scheduler).runEntityTask(any(Player.class), any(Runnable.class));

        permissionThreads.clear();
        long start = System.nanoTime();
        String token = panel.createBridgeSession(id, "Steve");
        long waited = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        assertNotNull(token, "the last reading still holds xcore.dashboard");
        assertTrue(permissionThreads.isEmpty(), "nothing read from Prism's thread");
        assertTrue(waited < 5_000, "bounded wait, " + waited + " ms");
        assertEquals(200, get("/api/testmod/raw", token).statusCode());
    }
}
