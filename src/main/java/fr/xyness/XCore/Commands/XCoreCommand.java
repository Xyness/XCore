package fr.xyness.XCore.Commands;

import fr.xyness.XCore.Lang.LangNamespace;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import com.mojang.brigadier.Command;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.suggestion.SuggestionProvider;

import fr.xyness.XCore.XCore;
import fr.xyness.XCore.Addon.AddonState;
import fr.xyness.XCore.Extension.XExtension;
import fr.xyness.XCore.Cache.PlayerCache;
import fr.xyness.XCore.Models.PlayerData;
import fr.xyness.XCore.Utils.LangManager;
import fr.xyness.XCore.Web.WebModule;
import fr.xyness.XCore.Web.WebPanel;
import io.papermc.paper.command.brigadier.Commands;
import io.papermc.paper.command.brigadier.CommandSourceStack;
import io.papermc.paper.plugin.lifecycle.event.types.LifecycleEvents;

import org.bukkit.Bukkit;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

/**
 * Registers the {@code /xcore} command using Paper's Brigadier lifecycle API.
 *
 * <h2>Subcommands</h2>
 * <ul>
 *   <li>{@code /xcore} — overview panel: version, uptime, database, addons, sync, dashboard</li>
 *   <li>{@code /xcore stats} — cache, API and circuit-breaker counters</li>
 *   <li>{@code /xcore addons} — every addon and every plugin built on XCore, with its version and state</li>
 *   <li>{@code /xcore dashboard} — web dashboard address and one-click login link</li>
 *   <li>{@code /xcore dashboard revoke [player]} — close one's own dashboard sessions, or a player's</li>
 *   <li>{@code /xcore reload} — reload the core, every addon and every plugin built on it</li>
 *   <li>{@code /xcore reload <name>} — reload one addon or plugin</li>
 *   <li>{@code /xcore clear-cache} — empty every cache region</li>
 *   <li>{@code /xcore player <name>} — look up a player</li>
 * </ul>
 *
 * <p>Every line comes from {@code lang/<code>.yml}, including the colours, the hover text and the
 * click actions, so the whole panel can be restyled without touching this class.</p>
 */
public class XCoreCommand {

    /** Settings that are read once at startup and cannot be re-applied by a reload. */
    private static final String RESTART_ONLY_HINT = "reload-restart-required";

    private final XCore core;

    /**
     * Creates a new XCoreCommand.
     *
     * @param core The XCore plugin instance.
     */
    public XCoreCommand(XCore core) {
        this.core = core;
    }

    /** Suggests online player names. */
    private final SuggestionProvider<CommandSourceStack> playerSuggestions = (ctx, builder) -> {
        String input = builder.getRemainingLowerCase();
        for (Player p : Bukkit.getOnlinePlayers()) {
            if (p.getName().toLowerCase().startsWith(input)) {
                builder.suggest(p.getName());
            }
        }
        return builder.buildFuture();
    };

    /**
     * Suggests whose dashboard sessions can be closed: the names the open sessions were issued to,
     * then the connected players who have none.
     */
    private SuggestionProvider<CommandSourceStack> sessionOwnerSuggestions() {
        return (ctx, builder) -> {
            String input = builder.getRemainingLowerCase();
            java.util.Set<String> seen = new java.util.HashSet<>();
            if (core.getWebPanel() != null) {
                for (String name : core.getWebPanel().sessionOwners()) {
                    if (name.toLowerCase().startsWith(input) && seen.add(name.toLowerCase())) builder.suggest(name);
                }
            }
            for (Player p : Bukkit.getOnlinePlayers()) {
                if (p.getName().toLowerCase().startsWith(input) && seen.add(p.getName().toLowerCase())) builder.suggest(p.getName());
            }
            return builder.buildFuture();
        };
    }

    /** Suggests the names of the loaded addons and of the plugins built on XCore. */
    private SuggestionProvider<CommandSourceStack> addonSuggestions() {
        return (ctx, builder) -> {
            String input = builder.getRemainingLowerCase();
            for (XExtension extension : core.extensions().all()) {
                String name = extension.name();
                if (name.toLowerCase().startsWith(input)) {
                    builder.suggest(name);
                }
            }
            return builder.buildFuture();
        };
    }

    /** The permission of every {@code /xcore} subcommand but {@code dashboard}. */
    private static final String ADMIN_PERMISSION = "xcore.admin";

    /** Whether the sender may use the administration subcommands. */
    private static boolean isAdmin(CommandSourceStack source) {
        return source.getSender().hasPermission(ADMIN_PERMISSION);
    }

    /**
     * Registers the command with Paper's Brigadier lifecycle API.
     *
     * <p>{@code /xcore dashboard} is open to whoever holds {@code xcore.dashboard} as well: a
     * moderator gets their dashboard link without the rest of the command, which reloads, empties
     * caches and reads the installation.</p>
     */
    public void register() {
        core.getLifecycleManager().registerEventHandler(LifecycleEvents.COMMANDS, event -> {
            final Commands commands = event.registrar();
            commands.register(
                Commands.literal("xcore")
                    .requires(src -> isAdmin(src) || src.getSender().hasPermission(WebPanel.LOGIN_PERMISSION))
                    .executes(ctx -> {
                        // Someone who may only open the dashboard has nothing else here: /xcore
                        // alone gives them their link.
                        CommandSender sender = ctx.getSource().getSender();
                        if (sender.hasPermission(ADMIN_PERMISSION)) sendOverview(sender);
                        else handleDashboard(sender);
                        return Command.SINGLE_SUCCESS;
                    })
                    .then(Commands.literal("stats")
                        .requires(XCoreCommand::isAdmin)
                        .executes(ctx -> { handleStats(ctx.getSource().getSender()); return Command.SINGLE_SUCCESS; }))
                    .then(Commands.literal("addons")
                        .requires(XCoreCommand::isAdmin)
                        .executes(ctx -> { handleAddons(ctx.getSource().getSender()); return Command.SINGLE_SUCCESS; }))
                    .then(Commands.literal("dashboard")
                        .executes(ctx -> { handleDashboard(ctx.getSource().getSender()); return Command.SINGLE_SUCCESS; })
                        .then(Commands.literal("revoke")
                            .executes(ctx -> { handleDashboardRevoke(ctx.getSource().getSender()); return Command.SINGLE_SUCCESS; })
                            // Somebody else's sessions: an administrator's call, the console's too.
                            .then(Commands.argument("player", StringArgumentType.word())
                                .requires(XCoreCommand::isAdmin)
                                .suggests(sessionOwnerSuggestions())
                                .executes(ctx -> { handleDashboardRevokeOf(ctx.getSource().getSender(), StringArgumentType.getString(ctx, "player")); return Command.SINGLE_SUCCESS; }))))
                    .then(Commands.literal("reload")
                        .requires(XCoreCommand::isAdmin)
                        .executes(ctx -> { handleReload(ctx.getSource().getSender()); return Command.SINGLE_SUCCESS; })
                        .then(Commands.argument("addon", StringArgumentType.word())
                            .suggests(addonSuggestions())
                            .executes(ctx -> { handleReloadAddon(ctx.getSource().getSender(), StringArgumentType.getString(ctx, "addon")); return Command.SINGLE_SUCCESS; })
                        ))
                    .then(Commands.literal("clear-cache")
                        .requires(XCoreCommand::isAdmin)
                        .executes(ctx -> { handleClearCache(ctx.getSource().getSender()); return Command.SINGLE_SUCCESS; }))
                    .then(Commands.literal("profile")
                        .requires(XCoreCommand::isAdmin)
                        .executes(ctx -> { handleProfile(ctx.getSource().getSender()); return Command.SINGLE_SUCCESS; })
                        .then(Commands.literal("on")
                            .executes(ctx -> { handleProfileToggle(ctx.getSource().getSender(), true); return Command.SINGLE_SUCCESS; }))
                        .then(Commands.literal("off")
                            .executes(ctx -> { handleProfileToggle(ctx.getSource().getSender(), false); return Command.SINGLE_SUCCESS; }))
                        .then(Commands.literal("reset")
                            .executes(ctx -> { handleProfileReset(ctx.getSource().getSender()); return Command.SINGLE_SUCCESS; })))
                    .then(Commands.literal("diag")
                        .requires(XCoreCommand::isAdmin)
                        .executes(ctx -> { handleDiag(ctx.getSource().getSender()); return Command.SINGLE_SUCCESS; }))
                    .then(Commands.literal("player")
                        .requires(XCoreCommand::isAdmin)
                        .then(Commands.argument("name", StringArgumentType.word())
                            .suggests(playerSuggestions)
                            .executes(ctx -> { handlePlayer(ctx.getSource().getSender(), StringArgumentType.getString(ctx, "name")); return Command.SINGLE_SUCCESS; })
                        ))
                    .build(),
                "XCore admin commands"
            );
        });
    }

    private LangManager lang() { return core.langManager(); }

    private void send(CommandSender to, String key, String... replacements) {
        to.sendMessage(lang().getComponent(key, replacements));
    }

    // -------------------------------------------------------------------------
    // Formatting helpers
    // -------------------------------------------------------------------------

    /**
     * Groups thousands with a space — readable in every language this plugin ships, and never
     * ambiguous the way a comma or a dot would be.
     */
    private String number(long value) {
        String digits = Long.toString(Math.abs(value));
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < digits.length(); i++) {
            if (i > 0 && (digits.length() - i) % 3 == 0) out.append(' ');
            out.append(digits.charAt(i));
        }
        return (value < 0 ? "-" : "") + out;
    }

    /** Renders a duration with the two largest units that carry information. */
    private String duration(long millis) {
        long seconds = Math.max(0, millis / 1000);
        long days = seconds / 86400;
        long hours = (seconds % 86400) / 3600;
        long minutes = (seconds % 3600) / 60;

        String d = lang().getMessageString("unit-day");
        String h = lang().getMessageString("unit-hour");
        String m = lang().getMessageString("unit-minute");
        String s = lang().getMessageString("unit-second");

        if (days > 0) return days + d + " " + hours + h;
        if (hours > 0) return hours + h + " " + minutes + m;
        if (minutes > 0) return minutes + m;
        return seconds + s;
    }

    /** The translated label for an addon state. */
    private String stateLabel(AddonState state) {
        return lang().getMessageString(switch (state) {
            case ENABLED -> "addon-state-enabled";
            case LOADED, ENABLING -> "addon-state-loading";
            case DISABLING, DISABLED -> "addon-state-disabled";
            case ERRORED -> "addon-state-errored";
        });
    }

    /** The on/off label used by every status row. */
    private String onOff(boolean on) {
        return lang().getMessageString(on ? "status-on" : "status-off");
    }

    /**
     * Escapes a value that will be interpolated inside a MiniMessage tag argument.
     * A stray quote would silently swallow the rest of the line.
     */
    private String tagSafe(String value) {
        return value == null ? "" : value.replace("'", "").replace("\"", "");
    }

    // -------------------------------------------------------------------------
    // /xcore
    // -------------------------------------------------------------------------

    private void sendOverview(CommandSender sender) {
        List<XExtension> extensions = core.extensions().all();
        long enabled = extensions.stream().filter(e -> e.state() == AddonState.ENABLED).count();

        send(sender, "bar");
        send(sender, "info-header", "version", core.getPluginMeta().getVersion());
        send(sender, "info-subtitle");
        send(sender, "blank");

        send(sender, "info-server",
            "name", core.getServerName(),
            "software", Bukkit.getVersion());
        send(sender, "info-uptime",
            "value", duration(System.currentTimeMillis() - core.getStartTimeMillis()),
            "players", String.valueOf(Bukkit.getOnlinePlayers().size()));
        send(sender, "info-database",
            "type", core.getDatabaseType().name(),
            "reads", number(core.playerCache().getDbReads()),
            "writes", number(core.playerCache().getDbWrites()));
        send(sender, "info-addons",
            "enabled", String.valueOf(enabled),
            "total", String.valueOf(extensions.size()),
            "list", addonHoverList(extensions));
        send(sender, "info-sync",
            "status", onOff(core.getSyncManager() != null && core.getSyncManager().isRunning()),
            "backend", lang().getMessageString(core.getJedisPool() != null ? "sync-backend-redis" : "sync-backend-database"));

        if (core.getWebPanel() != null) {
            send(sender, "info-dashboard", "url", tagSafe(dashboardUrl()));
        } else {
            send(sender, "info-dashboard-off");
        }

        send(sender, "blank");
        send(sender, "info-commands");
        for (String key : new String[]{"cmd-stats", "cmd-addons", "cmd-player",
                                       "cmd-dashboard", "cmd-profile", "cmd-diag",
                                       "cmd-reload", "cmd-clear-cache"}) {
            send(sender, key);
        }
        send(sender, "bar");
    }

    /** The roster shown when hovering the addon counter: addons and plugins built on XCore. */
    private String addonHoverList(List<XExtension> extensions) {
        if (extensions.isEmpty()) return tagSafe(lang().getMessageString("info-addons-none"));
        List<String> rows = new ArrayList<>();
        for (XExtension extension : extensions) {
            rows.add(lang().getMessage("info-addons-entry",
                "name", extension.name(),
                "version", extension.version(),
                "state", stateLabel(extension.state())));
        }
        return tagSafe(String.join("<newline>", rows));
    }

    // -------------------------------------------------------------------------
    // /xcore profile
    // -------------------------------------------------------------------------

    /**
     * Prints the heaviest event handlers, addon by addon.
     *
     * <p>Every addon runs under XCore's plugin identity, so a timings report blames XCore for
     * everything they do. This is the only place that can say which addon actually spent the time.
     * Plugins built on XCore are named by the server's own tools, and timed here too, under the same
     * {@code Name/Listener#Event} keys, so the two kinds stay comparable in one report.</p>
     */
    private void handleProfile(CommandSender sender) {
        fr.xyness.XCore.Utils.Profiler profiler = core.profiler();

        send(sender, "bar");
        send(sender, "profile-header");
        send(sender, "blank");

        if (!fr.xyness.XCore.Utils.Profiler.isEnabled()) {
            send(sender, "profile-disabled");
            send(sender, "bar");
            return;
        }

        List<fr.xyness.XCore.Utils.Profiler.Entry> top = profiler.top(12);
        if (top.isEmpty()) {
            send(sender, "profile-empty");
            send(sender, "bar");
            return;
        }

        long window = profiler.windowSeconds();
        send(sender, "profile-window",
            "seconds", number(window),
            "keys", String.valueOf(profiler.size()));
        send(sender, "blank");

        for (fr.xyness.XCore.Utils.Profiler.Entry entry : top) {
            send(sender, "profile-entry",
                "key", entry.key(),
                "calls", number(entry.calls()),
                "total", String.format(java.util.Locale.US, "%.1f", entry.totalMillis()),
                "avg", String.format(java.util.Locale.US, "%.1f", entry.avgMicros()),
                "max", String.format(java.util.Locale.US, "%.1f", entry.maxMicros()),
                "per_second", String.format(java.util.Locale.US, "%.2f", entry.totalMillis() / window));
        }

        send(sender, "blank");
        send(sender, "profile-hint");
        send(sender, "bar");
    }

    /** Switches sampling on or off without a restart. */
    private void handleProfileToggle(CommandSender sender, boolean on) {
        core.profiler().setEnabled(on);
        send(sender, on ? "profile-turned-on" : "profile-turned-off");
    }

    /** Starts a fresh measurement window. */
    private void handleProfileReset(CommandSender sender) {
        core.profiler().reset();
        send(sender, "profile-reset");
    }

    // -------------------------------------------------------------------------
    // /xcore diag
    // -------------------------------------------------------------------------

    /**
     * Writes everything a support request needs into one file, and says where it is.
     *
     * <p>Versions, platform, database, cache and pool state, addon roster, the settings that shape
     * behaviour — the questions that otherwise take four round trips to ask.</p>
     */
    private void handleDiag(CommandSender sender) {
        List<XExtension> extensions = core.extensions().all();
        StringBuilder out = new StringBuilder();
        String stamp = java.time.LocalDateTime.now().format(XCore.FORMATTER);

        out.append("XCore diagnostic — ").append(stamp).append('\n');
        out.append("========================================\n\n");

        out.append("[Platform]\n");
        out.append("  XCore        : ").append(core.getPluginMeta().getVersion()).append('\n');
        out.append("  Server       : ").append(Bukkit.getVersion()).append('\n');
        out.append("  Bukkit       : ").append(Bukkit.getBukkitVersion()).append('\n');
        out.append("  Java         : ").append(Runtime.version()).append('\n');
        out.append("  OS           : ").append(System.getProperty("os.name")).append(' ')
           .append(System.getProperty("os.arch")).append('\n');
        out.append("  CPUs         : ").append(Runtime.getRuntime().availableProcessors()).append('\n');
        Runtime runtime = Runtime.getRuntime();
        out.append("  Memory       : ").append(fr.xyness.XCore.Utils.Formats.bytes(runtime.totalMemory() - runtime.freeMemory()))
           .append(" used / ").append(fr.xyness.XCore.Utils.Formats.bytes(runtime.maxMemory())).append(" max\n");
        out.append("  Uptime       : ").append(duration(System.currentTimeMillis() - core.getStartTimeMillis())).append('\n');
        out.append("  Online       : ").append(Bukkit.getOnlinePlayers().size()).append('\n');
        out.append("  Worlds       : ").append(Bukkit.getWorlds().size()).append('\n');
        out.append('\n');

        out.append("[Storage]\n");
        out.append("  Database     : ").append(core.getDatabaseType().name()).append('\n');
        out.append("  Connections  : ").append(fr.xyness.XCore.Database.GuardedDataSource.getBorrowCount())
           .append(" borrowed, ").append(fr.xyness.XCore.Database.GuardedDataSource.getTickThreadBorrowCount())
           .append(" of them from a tick thread while the server ran (the console names each call site)\n");
        out.append("  Pool         : ").append(core.getDataSource().getMaximumPoolSize()).append(" max\n");
        out.append("  Redis        : ").append(core.getJedisPool() != null ? "connected" : "off").append('\n');
        out.append("  Sync         : ").append(core.getSyncManager() != null && core.getSyncManager().isRunning()
                ? "running (" + (core.getJedisPool() != null ? "redis" : "database") + ")" : "off").append('\n');
        out.append("  Server name  : ").append(core.getServerName()).append('\n');
        if (core.getSyncManager() != null) {
            out.append("  Sync signing : ").append(core.getSyncManager().isSigning() ? "on" : "off (cross-server.secret empty)")
               .append(", ").append(core.getSyncManager().rejectedMessages()).append(" message(s) dropped\n");
        }
        out.append('\n');

        out.append("[Caches]\n");
        PlayerCache<PlayerData> cache = core.playerCache();
        out.append("  L1 players   : ").append(cache.getL1Size()).append(" entries, ")
           .append(String.format(java.util.Locale.US, "%.1f", cache.getL1HitRate() * 100)).append("% hit rate\n");
        out.append("  DB reads     : ").append(cache.getDbReads()).append('\n');
        out.append("  Buffered     : ").append(core.playerDAO().writeBuffer().getColumnsWritten())
           .append(" column writes in ").append(core.playerDAO().writeBuffer().getStatementCount())
           .append(" statements, ").append(core.playerDAO().writeBuffer().pendingPlayers())
           .append(" player(s) waiting\n");
        out.append("  Rejections   : ").append(fr.xyness.XCore.Utils.RejectedTaskPolicy.getRejectionCount())
           .append(" (").append(fr.xyness.XCore.Utils.RejectedTaskPolicy.getTickRescueCount())
           .append(" kept off a tick thread)\n");
        out.append("  Mojang API   : ").append(cache.getApiCalls()).append(" calls, ")
           .append(cache.getApiFailures()).append(" failures, ")
           .append(cache.getApiRateLimits()).append(" rate limits\n");
        out.append("  Breaker      : ").append(cache.getCircuitBreaker().getState()).append('\n');
        out.append('\n');

        if (core.getCoinsManager() != null) {
            fr.xyness.XCore.Economy.EconomyStats eco = core.getCoinsManager().stats();
            out.append("[Economy]\n");
            out.append("  Vault waits  : ").append(eco.vaultWaits()).append(String.format(java.util.Locale.US,
                    ", mean %.1f ms, max %.1f ms, ", eco.vaultMeanMillis(), eco.vaultMaxMillis()))
               .append(eco.vaultSlow()).append(" over 1 s, ").append(eco.vaultTimeouts()).append(" timed out\n");
            out.append("  Tick misses  : ").append(eco.unknownBalancesOnTick())
               .append(" balance(s) asked on a server thread before this server knew them (answered 0)\n");
            out.append('\n');
        }

        if (core.network() != null) {
            out.append("[Network]\n");
            for (fr.xyness.XCore.Network.ServerInfo info : core.network().servers()) {
                out.append("  ").append(String.format("%-18s", info.name()))
                   .append(info.online()).append('/').append(info.maximum()).append(" players, ")
                   .append(String.format(java.util.Locale.US, "%.1f", info.tps())).append(" TPS")
                   .append(info.local() ? "  (this server)" : "")
                   .append('\n');
            }
            out.append('\n');
        }

        // Plugins built on XCore next to the addons: support needs to know which form each one
        // takes, since a 1.x addon jar left behind is refused and named below.
        out.append("[Addons and plugins]\n");
        if (extensions.isEmpty()) {
            out.append("  (none)\n");
        } else {
            for (XExtension extension : extensions) {
                out.append("  ").append(String.format("%-18s", extension.name()))
                   .append(" v").append(String.format("%-10s", extension.version()))
                   .append(' ').append(extension.kind() == XExtension.Kind.PLUGIN ? "plugin" : "addon ")
                   .append("  ").append(extension.state())
                   .append("  listeners=").append(core.getListenerRegistry().getListenerCount(extension.name()));
                fr.xyness.XCore.Utils.Updater updater = extension.updater();
                if (updater != null && updater.isUpdateAvailable()) {
                    out.append("  update available: ").append(updater.getNewVersionAvailable());
                }
                out.append('\n');
            }
        }
        if (core.getAddonManager() != null) {
            for (Map.Entry<String, String> refused : core.getAddonManager().getRefused().entrySet()) {
                out.append("  not loaded       ").append(refused.getKey()).append(" (")
                   .append(refused.getValue()).append(")\n");
            }
        }
        out.append('\n');

        out.append("[Core settings]\n");
        for (String key : new String[]{"language", "debug", "profiling", "database-type", "cross-server.enabled",
                "cross-server.redis.enabled", "web-dashboard.enabled", "economy.enabled",
                "cache.max-size", "cache.ttl-minutes", "migrate-uuid-changes", "refuse-login-when-data-unavailable"}) {
            out.append("  ").append(String.format("%-28s", key)).append(" = ")
               .append(core.getConfig().get(key)).append('\n');
        }
        // Who follows a player whose UUID changed: a plugin missing here keeps its data under the old one.
        if (core.uuidChanges() != null) {
            List<String> owners = core.uuidChanges().owners();
            out.append("  ").append(String.format("%-28s", "uuid change handlers")).append(" = ")
               .append(owners.isEmpty() ? "(none)" : String.join(", ", owners)).append('\n');
        }
        out.append('\n');

        out.append("[Profiler]\n");
        if (!fr.xyness.XCore.Utils.Profiler.isEnabled()) {
            out.append("  off — enable with /xcore profile on\n");
        } else {
            for (fr.xyness.XCore.Utils.Profiler.Entry entry : core.profiler().top(25)) {
                out.append("  ").append(String.format("%-52s", entry.key()))
                   .append(String.format(java.util.Locale.US, " %8d calls  %9.1f ms total  %7.1f µs avg  %8.1f µs max",
                           entry.calls(), entry.totalMillis(), entry.avgMicros(), entry.maxMicros()))
                   .append('\n');
            }
        }

        java.io.File file = new java.io.File(core.getDataFolder(),
                "diagnostic-" + stamp.replace(':', '-').replace(' ', '_') + ".txt");

        // The rest reads the database, so it happens off the server thread — a support report is
        // not worth a stall, and the guarded pool would rightly complain about it.
        core.schedulerAdapter().runAsyncTask(() -> {
            out.append("\n[Players table]\n");
            appendColumnWidths(out);

            try {
                java.nio.file.Files.writeString(file.toPath(), out.toString(), java.nio.charset.StandardCharsets.UTF_8);
            } catch (java.io.IOException e) {
                core.schedulerAdapter().runGlobalTask(() -> send(sender, "diag-failed", "error", e.getMessage()));
                return;
            }

            core.schedulerAdapter().runGlobalTask(() -> {
                send(sender, "bar");
                send(sender, "diag-header");
                send(sender, "blank");
                send(sender, "diag-platform",
                    "version", core.getPluginMeta().getVersion(),
                    "software", Bukkit.getVersion(),
                    "java", Runtime.version().toString());
                send(sender, "diag-storage",
                    "type", core.getDatabaseType().name(),
                    "queries", number(fr.xyness.XCore.Database.GuardedDataSource.getBorrowCount()),
                    "blocking", number(fr.xyness.XCore.Database.GuardedDataSource.getTickThreadBorrowCount()));
                send(sender, "diag-addons",
                    "count", String.valueOf(extensions.size()),
                    "enabled", String.valueOf(extensions.stream()
                            .filter(e -> e.state() == AddonState.ENABLED).count()));
                send(sender, "blank");
                send(sender, "diag-written", "file", file.getName());
                send(sender, "bar");
            });
        });
    }

    /**
     * Measures how wide each column of {@code players} really is, and names the ones worth moving
     * to their own table. The whole row is read and pushed to Redis on every change, by every
     * addon, so a wide column is paid for by all of them.
     *
     * @param out The report being built.
     */
    private void appendColumnWidths(StringBuilder out) {
        java.util.Map<String, long[]> widths = new java.util.LinkedHashMap<>();
        int rows = 0;

        try (java.sql.Connection conn = core.getDataSource().getConnection();
             java.sql.PreparedStatement ps = conn.prepareStatement("SELECT * FROM players LIMIT 500");
             java.sql.ResultSet rs = ps.executeQuery()) {
            java.sql.ResultSetMetaData meta = rs.getMetaData();
            int count = meta.getColumnCount();
            while (rs.next()) {
                rows++;
                for (int i = 1; i <= count; i++) {
                    Object value = rs.getObject(i);
                    int length = value == null ? 0 : String.valueOf(value).length();
                    long[] entry = widths.computeIfAbsent(meta.getColumnName(i), k -> new long[2]);
                    entry[0] += length;
                    entry[1] = Math.max(entry[1], length);
                }
            }
        } catch (java.sql.SQLException e) {
            out.append("  (could not be measured : ").append(e.getMessage()).append(")\n");
            return;
        }

        if (rows == 0) {
            out.append("  (no rows yet)\n");
            return;
        }

        out.append("  ").append(widths.size()).append(" columns, measured over ").append(rows).append(" row(s)\n");
        long total = 0;
        java.util.List<String> heavy = new java.util.ArrayList<>();
        for (java.util.Map.Entry<String, long[]> entry : widths.entrySet()) {
            long average = entry.getValue()[0] / rows;
            total += average;
            out.append("  ").append(String.format("%-28s", entry.getKey()))
               .append(String.format("%5d avg  %6d max%n", average, entry.getValue()[1]));
            if (average > 128) heavy.add(entry.getKey());
        }
        out.append("  ").append(String.format("%-28s", "row total")).append(String.format("%5d avg%n", total));
        if (!heavy.isEmpty()) {
            out.append("  Wide columns, worth moving to their own table : ")
               .append(String.join(", ", heavy)).append('\n');
        }
    }

    // -------------------------------------------------------------------------
    // /xcore stats
    // -------------------------------------------------------------------------

    private void handleStats(CommandSender sender) {
        PlayerCache<PlayerData> cache = core.playerCache();

        send(sender, "bar");
        send(sender, "stats-header");
        send(sender, "blank");
        send(sender, "stats-database",
            "type", core.getDatabaseType().name(),
            "reads", number(cache.getDbReads()),
            "writes", number(cache.getDbWrites()));
        send(sender, "stats-l1-cache",
            "hit_rate", String.format("%.1f", cache.getL1HitRate() * 100),
            "size", number(cache.getL1Size()));
        send(sender, "stats-redis", "status", onOff(core.getJedisPool() != null));
        send(sender, "stats-cross-server",
            "status", onOff(core.getSyncManager() != null && core.getSyncManager().isRunning()));
        send(sender, "blank");
        send(sender, "stats-mojang-api",
            "calls", number(cache.getApiCalls()),
            "failures", number(cache.getApiFailures()),
            "rate_limits", number(cache.getApiRateLimits()));
        send(sender, "stats-mojang-cache",
            "hits", number(cache.getMojangCacheHits()),
            "misses", number(cache.getMojangCacheMisses()));
        send(sender, "stats-skin-cache",
            "hits", number(cache.getSkinCacheHits()),
            "misses", number(cache.getSkinCacheMisses()));
        send(sender, "stats-circuit-breaker",
            "state", cache.getCircuitBreaker().getState().name());
        send(sender, "bar");
    }

    // -------------------------------------------------------------------------
    // /xcore addons
    // -------------------------------------------------------------------------

    private void handleAddons(CommandSender sender) {
        List<XExtension> extensions = core.extensions().all();

        send(sender, "bar");
        send(sender, "addons-header", "count", String.valueOf(extensions.size()));
        send(sender, "blank");

        if (extensions.isEmpty()) {
            send(sender, "addons-empty");
        } else {
            for (XExtension extension : extensions) {
                send(sender, "addons-entry",
                    "name", extension.name(),
                    "version", extension.version(),
                    "state", stateLabel(extension.state()));
            }
        }
        send(sender, "bar");
    }

    // -------------------------------------------------------------------------
    // /xcore dashboard
    // -------------------------------------------------------------------------

    /**
     * The address the dashboard is reachable at.
     *
     * <p>{@code web-dashboard.public-url} wins when set, because only the administrator knows the
     * hostname behind a reverse proxy. Otherwise the dashboard's own bind address is used, then the
     * server's, and {@code localhost} when both bind every interface.</p>
     */
    private String dashboardUrl() {
        String configured = core.getConfig().getString("web-dashboard.public-url", "");
        if (configured != null && !configured.isBlank()) {
            String url = configured.trim();
            while (url.endsWith("/")) url = url.substring(0, url.length() - 1);
            // A scheme is not optional: the client refuses to open a link without one, and the
            // administrator writing "panel.example.com" is the likely case.
            if (!url.startsWith("http://") && !url.startsWith("https://")) url = "http://" + url;
            return url;
        }
        // A dashboard bound to one address answers there and nowhere else, whatever address the
        // game server itself was given.
        String host = core.getConfig().getString("web-dashboard.bind-address", "");
        if (WebPanel.listensEverywhere(host)) host = Bukkit.getIp();
        if (host == null || host.isBlank() || "0.0.0.0".equals(host)) host = "localhost";
        host = host.trim();
        if (host.contains(":") && !host.startsWith("[")) host = "[" + host + "]";
        return "http://" + host + ":" + core.getConfig().getInt("web-dashboard.port", 8085);
    }

    private void handleDashboard(CommandSender sender) {
        send(sender, "bar");
        send(sender, "dashboard-header");
        send(sender, "blank");

        if (core.getWebPanel() == null) {
            boolean enabledInConfig = core.getConfig().getBoolean("web-dashboard.enabled", false);
            send(sender, "dashboard-status", "status", onOff(false));
            send(sender, enabledInConfig ? "dashboard-failed" : "dashboard-disabled");
            send(sender, "bar");
            return;
        }

        String url = tagSafe(dashboardUrl());
        List<WebModule> modules = core.getWebPanel().getModules();
        List<String> names = new ArrayList<>();
        for (WebModule m : modules) names.add(m.getName());

        send(sender, "dashboard-status", "status", onOff(true));
        send(sender, "dashboard-address", "url", url);
        send(sender, "dashboard-modules",
            "count", String.valueOf(modules.size()),
            "list", tagSafe(names.isEmpty() ? lang().getMessageString("dashboard-modules-none")
                                            : String.join("<newline>", names)));
        send(sender, "blank");

        // A player gets a link that logs them in; nothing has to be configured, and the token is
        // never displayed — it travels inside the URL and the page removes it on arrival.
        //
        // In the fragment (#token=), not the query string: a browser never sends the fragment, so
        // the token stays out of every access log on the way — the reverse proxy's, the CDN's — and
        // out of the Referer of anything the page loads. In the query it was written down by each.
        // The page has always read both, so a ?token= link from an older version still works.
        //
        // The dashboard follows the reader's own permissions, and opening it at all takes
        // xcore.dashboard: an administrator who only has xcore.admin sees the address, and is told
        // what a link needs rather than handed one that would be refused.
        if (sender instanceof Player player && !player.hasPermission(WebPanel.LOGIN_PERMISSION)) {
            send(sender, "dashboard-login-denied", "permission", WebPanel.LOGIN_PERMISSION);
        } else if (sender instanceof Player player) {
            // A one-time code rather than the session token: the link opens a session once, within
            // five minutes, and is worth nothing after that, wherever it ends up.
            String code = core.getWebPanel().createLoginCode(player.getUniqueId(), player.getName());
            // As the panel applies it: a setting of 0 or past the maximum is a week.
            long ttl = core.getWebPanel().sessionHours();
            send(sender, "dashboard-login", "url", tagSafe(url + "/#code=" + code));
            send(sender, "dashboard-login-once", "minutes", String.valueOf(WebPanel.LINK_CODE_MILLIS / 60_000L));
            send(sender, "dashboard-login-ttl", "hours", String.valueOf(ttl));
            send(sender, "dashboard-login-away", "away", core.getWebPanel().offlineTrustLabel());
            send(sender, "dashboard-login-revoke");
        } else {
            // The console has no browser to click into, and echoing a token into the log is the
            // one place it should never end up.
            send(sender, "dashboard-login-console");
        }
        if (sender.hasPermission(ADMIN_PERMISSION)) send(sender, "dashboard-revoke-other");
        send(sender, "bar");
    }

    /** Closes every dashboard session the caller opened, in case a link went astray. */
    private void handleDashboardRevoke(CommandSender sender) {
        if (core.getWebPanel() == null) {
            send(sender, "dashboard-status", "status", onOff(false));
            return;
        }
        if (!(sender instanceof Player player)) {
            // The console opens none, and closes a player's by name.
            send(sender, "dashboard-revoke-console");
            return;
        }
        int closed = core.getWebPanel().revokeSessions(player.getUniqueId());
        send(sender, closed > 0 ? "dashboard-revoked" : "dashboard-revoked-none",
            "count", String.valueOf(closed));
    }

    /**
     * Closes every dashboard session of another player: one who left the staff, lost a rank while
     * away from this server, or whose link went astray. Their next link comes from the game, where
     * their permissions are read again.
     */
    private void handleDashboardRevokeOf(CommandSender sender, String name) {
        if (core.getWebPanel() == null) {
            send(sender, "dashboard-status", "status", onOff(false));
            return;
        }
        int closed = core.getWebPanel().revokeSessions(name);
        if (closed > 0) {
            core.logger().sendInfo("Dashboard sessions of <aqua>" + name + "</aqua> closed by <aqua>" + sender.getName()
                    + "</aqua> (" + closed + ").");
        }
        send(sender, closed > 0 ? "dashboard-revoked-player" : "dashboard-revoked-player-none",
            "player", name,
            "count", String.valueOf(closed));
    }

    // -------------------------------------------------------------------------
    // /xcore reload
    // -------------------------------------------------------------------------

    /**
     * Reloads everything that can be reloaded without a restart: the core configuration, all
     * language files, the dashboard strings, the economy definitions, and every enabled addon.
     *
     * <p>What it deliberately does not touch is reported to the sender rather than left implicit —
     * the database pool, Redis, the cache sizes and the dashboard socket are built once at startup
     * from values that cannot change under a running server.</p>
     */
    private void handleReload(CommandSender sender) {
        core.reloadConfig();
        core.langManager().reload();
        core.logger().setDebug(core.getConfig().getBoolean("debug", false));
        // Debug was read once at startup by the pool's tick-thread alarm: switching it on here and
        // reloading used to leave the alarm as quiet as before.
        fr.xyness.XCore.Database.GuardedDataSource.setWarnOnTickThread(
                core.getConfig().getBoolean("debug", false) || core.getConfig().getBoolean("profiling", false));

        // The dashboard serves its own strings to the browser; a language change has to reach it
        // too, otherwise the setting looks like it needs a restart. Its session settings as well:
        // how long a link lasts, and how long a session goes on without its owner in game.
        if (core.getWebPanel() != null) {
            core.getWebPanel().reloadStrings();
            core.getWebPanel().reloadSettings();
        }
        if (core.getCoinsManager() != null) core.getCoinsManager().reload();

        // Addons and plugins built on XCore alike. The registry catches what a reload hook throws
        // and reports it, so a failure now lands in the failed list instead of only in the console.
        List<String> reloaded = new ArrayList<>();
        List<String> failed = new ArrayList<>();
        for (XExtension extension : core.extensions().all()) {
            if (extension.state() != AddonState.ENABLED) continue;
            if (core.extensions().reload(extension)) reloaded.add(extension.name());
            else failed.add(extension.name());
        }

        // Not "reloaded" over a config.yml that was not read: the settings in use are the old ones,
        // and the next restart would refuse to start on that file.
        String problem = core.configProblem();
        if (problem != null) {
            send(sender, "reload-config-invalid", "problem", fr.xyness.XCore.Utils.YamlFiles.forConsole(problem));
        } else {
            send(sender, "reload-core");
        }
        if (!reloaded.isEmpty()) {
            send(sender, "reload-addons",
                "count", String.valueOf(reloaded.size()),
                "list", tagSafe(String.join(", ", reloaded)));
        } else {
            send(sender, "reload-addons-none");
        }
        if (!failed.isEmpty()) {
            send(sender, "reload-addons-failed", "list", tagSafe(String.join(", ", failed)));
        }
        send(sender, RESTART_ONLY_HINT);
    }

    private void handleReloadAddon(CommandSender sender, String addonName) {
        java.util.Optional<XExtension> extension = core.extensions().find(addonName);
        if (extension.isEmpty()) {
            send(sender, "addon-not-found", "name", addonName);
            return;
        }
        String name = extension.get().name();
        if (core.extensions().reload(extension.get())) {
            send(sender, "reload-addon-success", "name", name);
        } else {
            send(sender, "reload-addons-failed", "list", tagSafe(name));
        }
    }

    // -------------------------------------------------------------------------
    // /xcore clear-cache
    // -------------------------------------------------------------------------

    private void handleClearCache(CommandSender sender) {
        core.playerCache().clearAll();
        fr.xyness.XCore.Gui.GuiUtils.clearHeadCache();
        send(sender, "clear-cache-success");
    }

    // -------------------------------------------------------------------------
    // /xcore player <name>
    // -------------------------------------------------------------------------

    private void handlePlayer(CommandSender sender, String name) {
        send(sender, "player-loading", "name", LangNamespace.escape(name));

        core.playerCache().getPlayer(name).thenAccept(opt -> {
            if (opt.isEmpty()) {
                send(sender, "player-not-found", "name", LangNamespace.escape(name));
                return;
            }
            PlayerData data = opt.get();
            boolean online = Bukkit.getPlayerExact(data.getName()) != null;

            send(sender, "bar");
            send(sender, "player-header", "name", LangNamespace.escape(data.getName()),
                "status", lang().getMessageString(online ? "player-online" : "player-offline"));
            send(sender, "blank");
            send(sender, "player-server-uuid", "value", data.getUuid().toString());
            send(sender, "player-mojang-uuid", "value", shown(data.getMojangUUID()));
            send(sender, "player-texture", "value", shown(data.getTexture()));
            send(sender, "player-last-login", "value", shown(data.getTargetData("last_login")));
            send(sender, "player-last-logout", "value", shown(data.getTargetData("last_logout")));

            Map<String, Object> custom = new java.util.LinkedHashMap<>();
            for (Map.Entry<String, Object> entry : data.getData().entrySet()) {
                if (!"last_login".equals(entry.getKey()) && !"last_logout".equals(entry.getKey())) {
                    custom.put(entry.getKey(), entry.getValue());
                }
            }
            if (!custom.isEmpty()) {
                send(sender, "blank");
                send(sender, "player-data-header", "count", String.valueOf(custom.size()));
                for (Map.Entry<String, Object> entry : custom.entrySet()) {
                    // Columns of every plugin, some written from what players typed: shown as text (F2).
                    send(sender, "player-data-entry",
                        "key", LangNamespace.escape(entry.getKey()),
                        "value", LangNamespace.escape(String.valueOf(entry.getValue())));
                }
            }
            send(sender, "bar");
        });
    }

    /** A stored value as text (its tags shown, not run), or the translated placeholder when missing. */
    private String shown(Object value) {
        String text = value == null ? "" : String.valueOf(value);
        return text.isBlank() || "null".equals(text) ? lang().getMessageString("value-none") : LangNamespace.escape(text);
    }

    /** Renders a missing value as the translated placeholder rather than {@code null}. */
    private String nonNull(Object value) {
        String text = value == null ? "" : String.valueOf(value);
        return text.isBlank() || "null".equals(text) ? lang().getMessageString("value-none") : text;
    }
}
