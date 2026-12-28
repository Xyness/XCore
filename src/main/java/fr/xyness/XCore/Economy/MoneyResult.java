package fr.xyness.XCore.Economy;

/**
 * How a withdrawal or a deposit ended, for callers that must not guess.
 *
 * <p>{@link Money#withdraw} and {@link Money#deposit} answer {@code true} or {@code false}, and
 * {@code false} also covered the case where the database failed while the statement was on its
 * way: the money may then have moved all the same. A shop that gives the item back on
 * {@code false} could then hand out goods paid for, or refund a payment that never happened.
 * {@link Money#withdrawResult} and {@link Money#depositResult} tell the three cases apart.</p>
 */
public enum MoneyResult {
    /** The full amount moved. */
    SUCCESS,
    /** Nothing moved: refused (insufficient funds, no account, cap) or failed before anything was sent. */
    FAILED,
    /**
     * Nobody can say: the database or the other plugin's economy failed while the operation was
     * under way. Do not undo or redo it automatically; log it for an admin to check.
     */
    UNKNOWN;

    /** @return Whether the money moved for sure. */
    public boolean succeeded() {
        return this == SUCCESS;
    }
}
