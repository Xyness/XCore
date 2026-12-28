package fr.xyness.XCore.API;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;

import org.bukkit.entity.Player;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import com.zaxxer.hikari.HikariDataSource;

import redis.clients.jedis.JedisPool;

import fr.xyness.XCore.XCore;
import fr.xyness.XCore.Integrations.FloodgateHook;
import fr.xyness.XCore.Models.PlayerData;
import fr.xyness.XCore.Models.PlayerTempData;
import fr.xyness.XCore.Utils.LangManager;
import fr.xyness.XCore.Utils.Logger;
import fr.xyness.XCore.Utils.SchedulerAdapter;

/**
 * Implementation of the {@link XCoreApi} interface.
 * <p>
 * Delegates all operations to the corresponding methods on the {@link XCore} plugin class
 * and its subsystems (cache, methods, logger, scheduler).
 * </p>
 */
public class XCoreApiService implements XCoreApi {

	/** Reference to the main plugin instance. */
	private final XCore main;

	/**
	 * Creates a new API service instance.
	 *
	 * @param main The main plugin instance to delegate to.
	 */
	public XCoreApiService(XCore main) {
		this.main = main;
	}

	@Override
	public @NotNull Optional<PlayerData> getPlayer(@NotNull UUID playerId) {
		return main.playerCache().getPlayerSync(playerId);
	}

	@Override
	public @NotNull CompletableFuture<Optional<PlayerData>> getPlayerAsync(@NotNull UUID playerId) {
		return main.playerCache().getPlayer(playerId);
	}

	@Override
	public @NotNull CompletableFuture<Map<UUID, Optional<PlayerData>>> getPlayersAsync(@NotNull List<UUID> playerIds) {
		return main.playerCache().getPlayers(playerIds);
	}

	@Override
	public @NotNull Optional<PlayerData> getPlayer(@NotNull String playerName) {
		return main.playerCache().getPlayerSync(playerName);
	}

	@Override
	public @NotNull CompletableFuture<Optional<PlayerData>> getPlayerAsync(@NotNull String playerName) {
		return main.playerCache().getPlayer(playerName);
	}

	@Override
	public @NotNull PlayerTempData getPlayerTempData(@NotNull UUID playerId) {
		return main.playerCache().getTempPlayerData(playerId);
	}

	@Override
	public @NotNull Logger getLogger() {
		return main.logger();
	}

	@Override
	public @NotNull SchedulerAdapter getSchedulerAdapter() {
		return main.schedulerAdapter();
	}

	@Override
	public @NotNull ColumnBuilder columnBuilder() {
		return new ColumnBuilder(main);
	}

	@Override
	public @NotNull CompletableFuture<Void> updatePlayerDataAsync(@NotNull UUID playerId, @NotNull String column, Object value) {
		// Capture old value for rollback
		var dataOpt = main.playerCache().getPlayerSync(playerId);
		Object oldValue = dataOpt.map(d -> d.getTargetData(column)).orElse(null);

		// Optimistic cache update
		dataOpt.ifPresent(data -> {
			data.setTargetData(column, value);
			main.playerCache().updateAfterWrite(data);
		});

		// Persist to DB, rollback cache on failure
		java.util.Map<String, Object> before = new java.util.HashMap<>();
		before.put(column, oldValue);
		return main.playerDAO().updateColumnAsync(playerId.toString(), column, value)
			.thenRun(() -> dataOpt.ifPresent(data -> fireUpdate(data, before)))
			.exceptionally(ex -> {
				main.logger().sendWarning("DB update failed for " + column + ", rolling back cache : " + ex.getMessage());
				dataOpt.ifPresent(data -> {
					if (oldValue != null) data.setTargetData(column, oldValue);
					main.playerCache().updateAfterWrite(data);
				});
				throw ex instanceof RuntimeException re ? re : new RuntimeException(ex);
			});
	}

	@Override
	public @NotNull CompletableFuture<Void> updatePlayerDataAsync(@NotNull UUID playerId, @NotNull Map<String, Object> values) {
		if (values.isEmpty()) return CompletableFuture.completedFuture(null);

		var dataOpt = main.playerCache().getPlayerSync(playerId);
		Map<String, Object> previous = new java.util.HashMap<>();
		dataOpt.ifPresent(data -> {
			values.forEach((column, value) -> {
				previous.put(column, data.getTargetData(column));
				data.setTargetData(column, value);
			});
			main.playerCache().updateAfterWrite(data);
		});

		return main.playerDAO().updateColumnsAsync(playerId.toString(), values)
			.thenRun(() -> dataOpt.ifPresent(data -> fireUpdate(data, previous)))
			.exceptionally(ex -> {
				main.logger().sendWarning("DB update failed for " + values.keySet() + ", rolling back cache : " + ex.getMessage());
				dataOpt.ifPresent(data -> {
					previous.forEach(data::setTargetData);
					main.playerCache().updateAfterWrite(data);
				});
				throw ex instanceof RuntimeException re ? re : new RuntimeException(ex);
			});
	}

	/**
	 * Fires {@link fr.xyness.XCore.Events.PlayerDataUpdateEvent} once a write reached the database,
	 * when anybody listens. It was declared and documented but never fired. Asynchronous, as the
	 * event says: sent from the pool when this runs on a server thread.
	 *
	 * @param data   The cached row, already holding the new values.
	 * @param before The columns written, with the values they had before.
	 */
	private void fireUpdate(PlayerData data, Map<String, Object> before) {
		try {
			fireUpdateNow(data, before);
		} catch (RuntimeException error) {
			// A notice must never turn a write that went through into a failure (and a rollback).
			main.logger().sendWarning("Could not fire PlayerDataUpdateEvent: " + error.getMessage());
		}
	}

	private void fireUpdateNow(PlayerData data, Map<String, Object> before) {
		if (fr.xyness.XCore.Events.PlayerDataUpdateEvent.getHandlerList().getRegisteredListeners().length == 0) return;
		PlayerData newData = new PlayerData(data.getUuid(), data.getName(), data.getTexture(), data.getMojangUUID());
		newData.setData(data.getData());
		PlayerData oldData = new PlayerData(data.getUuid(), data.getName(), data.getTexture(), data.getMojangUUID());
		Map<String, Object> old = new java.util.HashMap<>(data.getData());
		before.forEach((key, value) -> { if (value == null) old.remove(key); else old.put(key, value); });
		oldData.setData(old);
		Runnable fire = () -> {
			try {
				org.bukkit.Bukkit.getPluginManager().callEvent(new fr.xyness.XCore.Events.PlayerDataUpdateEvent(oldData, newData));
			} catch (Throwable error) {
				main.logger().sendWarning("A PlayerDataUpdateEvent listener failed: " + error.getMessage());
			}
		};
		if (org.bukkit.Bukkit.isPrimaryThread()) main.getExecutor().execute(fire); else fire.run();
	}

	@Override
	public long getPlaytime(@NotNull UUID playerId) {
		return main.playerCache().getPlayerSync(playerId)
				.map(data -> data.getTargetData("playtime", Long.class))
				.orElse(0L);
	}

	@Override
	public @NotNull fr.xyness.XCore.Database.TableManager tableManager() {
		return main.tableManager();
	}

	@Override
	public @NotNull fr.xyness.XCore.Database.QueryBuilder query(@NotNull String table) {
		return main.tableManager().query(table);
	}

	@Override
	public @NotNull fr.xyness.XCore.Delivery.DeliveryService delivery() {
		return main.delivery();
	}

	@Override
	public @NotNull fr.xyness.XCore.Economy.Money money() {
		return main.money();
	}

	@Override
	public @NotNull fr.xyness.XCore.Leaderboards.LeaderboardService leaderboards() {
		return main.leaderboards();
	}

	@Override
	public @NotNull fr.xyness.XCore.Network.NetworkRegistry network() {
		return main.network();
	}

	@Override
	public @NotNull fr.xyness.XCore.Integrations.RankResolver ranks() {
		return main.ranks();
	}

	@Override
	public @NotNull fr.xyness.XCore.Integrations.DiscordNotifier discord() {
		return main.discord();
	}

	@Override
	public @NotNull fr.xyness.XCore.Identity.UuidChanges uuidChanges() {
		return main.uuidChanges();
	}

	@Override
	public @NotNull HikariDataSource getDataSource() {
		return main.getDataSource();
	}

	@Override
	public @NotNull ExecutorService getDbExecutor() {
		return main.getDbExecutor();
	}

	@Override
	public @NotNull ExecutorService getExecutor() {
		return main.getExecutor();
	}

	@Override
	public boolean isRedisEnabled() {
		return main.getJedisPool() != null;
	}

	@Override
	public @Nullable JedisPool getJedisPool() {
		return main.getJedisPool();
	}

	@Override
	public @NotNull DatabaseType getDatabaseType() {
		return main.getDatabaseType();
	}

	@Override
	public @NotNull LangManager langManager() {
		return main.langManager();
	}

	@Override
	public boolean isBedrockPlayer(@NotNull Player player) {
		return FloodgateHook.isBedrockPlayer(player);
	}

	@Override
	public boolean isBedrockPlayer(@NotNull UUID uuid) {
		return FloodgateHook.isBedrockPlayer(uuid);
	}

}
