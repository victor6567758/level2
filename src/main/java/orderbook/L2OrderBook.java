package orderbook;

/**
 * Common contract implemented by every order-book variant (V1..V7)
 *
 * Semantics:
 * - Prices are non-negative long "ticks" (e.g. price-in-cents). No currency
 * conversion happens inside the book.
 * - This is a level 2 book: individual resting orders are tracked only so
 * that they can be cancelled by id; the public read API only exposes
 * aggregated price-level quantity, not per-order detail.
 * - NO_PRICE is returned by best-price queries when a side is empty.
 */
public interface L2OrderBook {

    long NO_PRICE = -1L;

    /**
     * Returned by handle-resolution methods when the requested order isn't live.
     */
    long INVALID_HANDLE = -1L;

    /**
     * Add a new resting order. orderId must be unique among currently-live
     * orders (undefined behaviour otherwise, matching a hot-path book that
     * trusts its caller).
     */
    void addOrder(long orderId, boolean isBid, long price, long qty);

    /**
     * Cancel a previously added, still-live order.
     *
     * @return true if the order was found and removed, false otherwise.
     */
    boolean cancelOrder(long orderId);

    /**
     * Best (highest) bid price, or NO_PRICE if there are no bids.
     */
    long bestBidPrice();

    /**
     * Best (lowest) ask price, or NO_PRICE if there are no asks.
     */
    long bestAskPrice();

    /**
     * Aggregate resting quantity at the current best bid, or 0 if none.
     */
    long bestBidQty();

    /**
     * Aggregate resting quantity at the current best ask, or 0 if none.
     */
    long bestAskQty();

    /**
     * Aggregate resting quantity at an arbitrary price level (0 if empty/out of range).
     */
    long qtyAtPrice(boolean isBid, long price);

    /**
     * Fill outPrices/outQtys (each must have length >= maxLevels) with up to
     * maxLevels price levels on the given side, ordered from best to worst (best bid =
     * highest price, best ask = lowest price). No allocation on the caller's part is required -
     * the arrays are supplied and reused across calls.
     *
     * @return the number of levels actually written (0..maxLevels).
     */
    int topLevels(boolean isBid, int maxLevels, long[] outPrices, long[] outQtys);

    /**
     * Reduce a live order's resting quantity by qty (e.g. a partial fill). The reduction
     * is capped at the order's remaining resting quantity. If the order's quantity reaches zero
     * it is fully removed, exactly as cancelOrder would.
     *
     * @return true if the order was found and reduced (or removed), false if it wasn't live.
     */
    boolean reduceQty(long orderId, long qty);

    /**
     * Increase a live order's resting quantity by qty (e.g. an order top-up). This is the
     * mirror image of reduceQty: unlike reduceQty, this can never cause the order to be
     * removed - it simply grows in place at its current price level, and the order does NOT
     * lose its FIFO time priority (unlike modifyOrder, which is a cancel/replace).
     *
     * @return true if the order was found and increased, false if it wasn't live.
     */
    boolean increaseQuantity(long orderId, long qty);

    /**
     * Cancel/replace: change a live order's price and/or quantity. This is implemented as a
     * cancel followed by a re-add under the same id, so - matching every real venue's behaviour -
     * the order loses its place in FIFO time priority at its (possibly new) price level.
     *
     * @return true if the order was found and modified, false if it wasn't live (nothing happens
     * in that case; it does not add a new order).
     */
    boolean modifyOrder(long orderId, long newPrice, long newQty);

    /**
     * Add an order and also return an opaque handle for it. The handle is a direct index
     * into this book's internal storage: reduceQtyByHandle, modifyByHandle and
     * cancelByHandle resolve it with no hashing at all, unlike the orderId-based
     * equivalents which must hash-lookup orderId first. The order remains fully usable
     * via its orderId too (this is exactly addOrder plus a returned handle, not a
     * separate addressing mode) - the handle is purely an optional fast path for callers who can
     * hold onto it, e.g. to apply several partial fills to the same resting order without
     * re-hashing orderId every time.
     */
    long addOrderReturningHandle(long orderId, boolean isBid, long price, long qty);

    /**
     * Resolve the current handle for a live, orderId-indexed order, paying one hash lookup so
     * that a caller can then make repeated reduceQtyByHandle/modifyByHandle
     * calls on it at zero hashing cost each. Returns INVALID_HANDLE if not live.
     */
    long handleForOrderId(long orderId);

    /**
     * Handle-addressed equivalent of cancelOrder.
     */
    boolean cancelByHandle(long handle);

    /**
     * Handle-addressed equivalent of reduceQty. Every call after the first on the same
     * handle is pure O(1) array/slot access with no hashing - the only exception is the terminal
     * call that fully drains the order, which still pays one hash-map removal to keep the
     * orderId index consistent.
     */
    boolean reduceQtyByHandle(long handle, long qty);

    /**
     * Handle-addressed equivalent of increaseQuantity.
     */
    boolean increaseQuantityByHandle(long handle, long qty);

    /**
     * Handle-addressed equivalent of modifyOrder. Unlike the cancel/re-add most
     * implementations historically used for a price change, this relocates the order to its
     * (possibly new) price level in place, so it never touches the orderId index at all - the
     * order keeps the same handle for its entire lifetime regardless of how many times its price
     * or quantity changes.
     */
    boolean modifyByHandle(long handle, long newPrice, long newQty);

    /**
     * Number of live orders currently resting in the book.
     */
    int orderCount();

    /**
     * Reset the book to empty, ready for reuse.
     */
    void clear();
}
