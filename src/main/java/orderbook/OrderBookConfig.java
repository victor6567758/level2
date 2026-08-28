package orderbook;

/**
 * Sizing information needed by the array-backed order book variants (V3-V8).
 * The map-based variants (V1, V2) ignore minPrice/maxPrice and simply use
 * maxOrders as an initial capacity hint.
 */
public final class OrderBookConfig {
    /**
     * Inclusive lowest tradeable price tick.
     */
    public final long minPrice;
    /**
     * Inclusive highest tradeable price tick.
     */
    public final long maxPrice;
    /**
     * Expected maximum number of simultaneously-live orders.
     */
    public final int maxOrders;

    public OrderBookConfig(long minPrice, long maxPrice, int maxOrders) {
        if (maxPrice < minPrice) {
            throw new IllegalArgumentException("maxPrice < minPrice");
        }
        this.minPrice = minPrice;
        this.maxPrice = maxPrice;
        this.maxOrders = maxOrders;
    }

    public int priceLevels() {
        return (int) (maxPrice - minPrice + 1);
    }

    public int priceToIndex(long price) {
        return (int) (price - minPrice);
    }

    public long indexToPrice(int index) {
        return minPrice + index;
    }
}
