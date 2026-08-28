package orderbook.v6;

import gnu.trove.stack.array.TIntArrayStack;
import orderbook.OrderBookConfig;
import orderbook.v5.BitmapPrimitiveArrayOrderBook;

public final class PooledArrayOrderBook extends BitmapPrimitiveArrayOrderBook {

    private final TIntArrayStack freeSlots;

    public PooledArrayOrderBook(OrderBookConfig cfg) {
        super(cfg);
        this.freeSlots = new TIntArrayStack(Math.max(16, cfg.maxOrders / 4));
    }

    @Override
    protected int allocateSlot() {
        if (freeSlots.size() > 0) {
            return freeSlots.pop();
        }
        return super.allocateSlot();
    }

    @Override
    protected void releaseSlot(int slot) {
        freeSlots.push(slot);
    }

    @Override
    public void clear() {
        super.clear();
        freeSlots.clear();
    }
}
