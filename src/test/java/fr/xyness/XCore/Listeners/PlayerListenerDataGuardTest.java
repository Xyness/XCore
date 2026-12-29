package fr.xyness.XCore.Listeners;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.net.InetAddress;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import org.bukkit.event.player.AsyncPlayerPreLoginEvent;
import org.bukkit.event.player.AsyncPlayerPreLoginEvent.Result;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.destroystokyo.paper.profile.PlayerProfile;

import fr.xyness.XCore.XCore;
import fr.xyness.XCore.Cache.PlayerCache;
import fr.xyness.XCore.Models.PlayerData;
import fr.xyness.XCore.Utils.LangManager;
import fr.xyness.XCore.Utils.Logger;
import net.kyori.adventure.text.Component;

/** M2: a login whose player data cannot be read is refused, unless the server chose otherwise. */
class PlayerListenerDataGuardTest {

    private final UUID id = UUID.fromString("00000000-0000-3000-8000-00000000a11c");
    private ExecutorService executor;
    private XCore core;
    private PlayerCache<PlayerData> cache;
    private Logger logger;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        executor = Executors.newFixedThreadPool(2);
        core = mock(XCore.class);
        cache = mock(PlayerCache.class);
        logger = mock(Logger.class);
        LangManager lang = mock(LangManager.class);
        when(lang.getComponent(anyString())).thenReturn(Component.text("data unavailable"));
        when(core.playerCache()).thenReturn(cache);
        when(core.langManager()).thenReturn(lang);
        when(core.logger()).thenReturn(logger);
        when(core.getExecutor()).thenReturn(executor);
        when(core.isRefuseLoginWhenDataUnavailable()).thenReturn(true);
    }

    @AfterEach
    void tearDown() {
        executor.shutdownNow();
    }

    @SuppressWarnings("removal")
    private AsyncPlayerPreLoginEvent login() throws Exception {
        PlayerProfile profile = mock(PlayerProfile.class);
        when(profile.getName()).thenReturn("Alice");
        when(profile.getId()).thenReturn(id);
        InetAddress address = InetAddress.getLoopbackAddress();
        AsyncPlayerPreLoginEvent event = new AsyncPlayerPreLoginEvent("Alice", address, address, id, false, profile);
        new PlayerListener(core).onPreLoginRecognise(event);
        return event;
    }

    private void databaseFails() {
        when(cache.loadPlayer(any(UUID.class), anyString()))
                .thenReturn(CompletableFuture.failedFuture(new java.sql.SQLException("database down")));
    }

    @Test
    void aFailedReadRefusesTheLogin() throws Exception {
        when(core.isMigrateUuidChanges()).thenReturn(true);
        databaseFails();
        assertEquals(Result.KICK_OTHER, login().getLoginResult());
        verify(logger).sendWarning(contains("Refused the login of Alice"));
    }

    @Test
    void aFailedReadRefusesTheLoginWithoutUuidMigration() throws Exception {
        when(core.isMigrateUuidChanges()).thenReturn(false);
        databaseFails();
        assertEquals(Result.KICK_OTHER, login().getLoginResult());
    }

    @Test
    void theSettingLetsPlayersInAnyway() throws Exception {
        when(core.isRefuseLoginWhenDataUnavailable()).thenReturn(false);
        when(core.isMigrateUuidChanges()).thenReturn(true);
        databaseFails();
        assertEquals(Result.ALLOWED, login().getLoginResult());
        when(core.isMigrateUuidChanges()).thenReturn(false);
        assertEquals(Result.ALLOWED, login().getLoginResult());
        verify(logger, never()).sendWarning(contains("Refused"));
    }

    @Test
    void aKnownPlayerIsLetIn() throws Exception {
        when(core.isMigrateUuidChanges()).thenReturn(true);
        when(cache.loadPlayer(eq(id), anyString()))
                .thenReturn(CompletableFuture.completedFuture(Optional.of(mock(PlayerData.class))));
        assertEquals(Result.ALLOWED, login().getLoginResult());
        when(core.isMigrateUuidChanges()).thenReturn(false);
        assertEquals(Result.ALLOWED, login().getLoginResult());
    }

    @Test
    void aDatabaseThatNeverAnswersRefusesAfterTheBound() throws Exception {
        when(core.isMigrateUuidChanges()).thenReturn(false);
        when(cache.loadPlayer(any(UUID.class), anyString())).thenReturn(new CompletableFuture<>());
        assertEquals(Result.KICK_OTHER, login().getLoginResult());
        verify(logger).sendWarning(contains("did not answer within"));
    }
}
