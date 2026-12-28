package fr.xyness.XCore.Economy;

import java.util.UUID;

import org.bukkit.event.Event;
import org.bukkit.event.HandlerList;

/**
 * Fired after a balance has changed in the database, whatever changed it: {@code /eco}, Vault,
 * {@code money()}, the API, deliveries, transfers, interest and scheduled payouts.
 *
 * <p>{@link BalanceChangeEvent} is fired before a change, can cancel it, and only by the
 * {@code /eco} commands; this one is a notice, for plugins that log or watch money movements, and
 * cannot be cancelled. It is asynchronous: do not touch the world from a listener.</p>
 *
 * <p>Fired on the server where the change was made. A change made on another server of the network
 * is not announced here.</p>
 */
public class BalanceChangedEvent extends Event {

    private static final HandlerList HANDLER_LIST = new HandlerList();

    private final UUID playerId;
    private final String currencyId;
    private final double newBalance;

    /**
     * @param playerId   The player's server UUID.
     * @param currencyId The currency.
     * @param newBalance The balance now stored.
     */
    public BalanceChangedEvent(UUID playerId, String currencyId, double newBalance) {
        super(true);
        this.playerId = playerId;
        this.currencyId = currencyId;
        this.newBalance = newBalance;
    }

    /** @return The player's server UUID. */
    public UUID getPlayerId() { return playerId; }

    /** @return The currency. */
    public String getCurrencyId() { return currencyId; }

    /** @return The balance now stored. */
    public double getNewBalance() { return newBalance; }

    @Override
    public HandlerList getHandlers() { return HANDLER_LIST; }

    public static HandlerList getHandlerList() { return HANDLER_LIST; }
}
