package orderbook.v4;

import gnu.trove.stack.array.TIntArrayStack;
import orderbook.L2OrderBook;
import orderbook.OrderBookConfig;
import orderbook.util.TwoLevelBitSet;

import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;

public final class PriceArrayBitmapOrderBook implements L2OrderBook {

    private static final class Order {
        /**
         * Identity, side and handle never change after construction.
         */
        private final long id;
        private final boolean isBid;
        private final int handle;

        /**
         * Qty changes on reduce; priceIndex changes on modify (relocate).
         */
        private long qty;
        private int priceIndex;

        /**
         * Intrusive list pointers, maintained by link/unlink.
         */
        private Order prev, next;

        Order(long id, boolean isBid, int priceIndex, long qty, int handle) {
            this.id = id;
            this.isBid = isBid;
            this.priceIndex = priceIndex;
            this.qty = qty;
            this.handle = handle;
        }
    }

    private final OrderBookConfig cfg;
    private final int levels;
    private final Order[] bidHead, bidTail;
    private final Order[] askHead, askTail;
    private final long[] bidQty, askQty;
    private final TwoLevelBitSet bidBits, askBits;
    private final Map<Long, Order> orderIndex;

    private Order[] handleSlots;
    private int nextFreeHandle = 0;
    private final TIntArrayStack freeHandles;

    private int bestBidIdx = -1;
    private int bestAskIdx = -1;

    public PriceArrayBitmapOrderBook(OrderBookConfig cfg) {
        this.cfg = cfg;
        this.levels = cfg.priceLevels();
        bidHead = new Order[levels];
        bidTail = new Order[levels];
        askHead = new Order[levels];
        askTail = new Order[levels];
        bidQty = new long[levels];
        askQty = new long[levels];
        bidBits = new TwoLevelBitSet(levels);
        askBits = new TwoLevelBitSet(levels);
        orderIndex = new HashMap<>(Math.max(16, (int) (cfg.maxOrders / 0.75f) + 1));
        handleSlots = new Order[Math.max(16, cfg.maxOrders)];
        freeHandles = new TIntArrayStack(Math.max(16, cfg.maxOrders / 4));
    }

    private int allocateHandle() {
        if (freeHandles.size() > 0) {
            return freeHandles.pop();
        }
        if (nextFreeHandle == handleSlots.length) {
            handleSlots = Arrays.copyOf(handleSlots, handleSlots.length * 2);
        }
        return nextFreeHandle++;
    }

    @Override
    public void addOrder(long orderId, boolean isBid, long price, long qty) {
        addOrderReturningHandle(orderId, isBid, price, qty);
    }

    @Override
    public long addOrderReturningHandle(long orderId, boolean isBid, long price, long qty) {
        int idx = cfg.priceToIndex(price);
        Order o = new Order(orderId, isBid, idx, qty, allocateHandle());

        if (isBid) {
            boolean wasEmpty = bidHead[idx] == null;
            appendTo(bidHead, bidTail, idx, o);
            bidQty[idx] += qty;
            if (wasEmpty) { bidBits.set(idx); }
            if (bestBidIdx == -1 || idx > bestBidIdx) { bestBidIdx = idx; }
        } else {
            boolean wasEmpty = askHead[idx] == null;
            appendTo(askHead, askTail, idx, o);
            askQty[idx] += qty;
            if (wasEmpty) { askBits.set(idx); }
            if (bestAskIdx == -1 || idx < bestAskIdx) { bestAskIdx = idx; }
        }
        orderIndex.put(orderId, o);
        handleSlots[o.handle] = o;
        return o.handle;
    }

    @Override
    public long handleForOrderId(long orderId) {
        Order o = orderIndex.get(orderId);
        return o == null ? INVALID_HANDLE : o.handle;
    }

    private static void appendTo(Order[] heads, Order[] tails, int idx, Order o) {
        Order tail = tails[idx];
        o.prev = tail;
        o.next = null;
        if (tail != null) { tail.next = o; } else { heads[idx] = o; }
        tails[idx] = o;
    }

    private static void unlink(Order[] heads, Order[] tails, int idx, Order o) {
        if (o.prev != null) { o.prev.next = o.next; } else { heads[idx] = o.next; }
        if (o.next != null) { o.next.prev = o.prev; } else { tails[idx] = o.prev; }
    }

    /**
     * Detach `o` from its current price level's list/qty/bitmap, updating best-index if needed.
     */
    private void detach(Order o) {
        int idx = o.priceIndex;
        if (o.isBid) {
            unlink(bidHead, bidTail, idx, o);
            bidQty[idx] -= o.qty;
            if (bidHead[idx] == null) {
                bidBits.clear(idx);
                if (idx == bestBidIdx) { bestBidIdx = bidBits.highestSetAtOrBelow(idx - 1); }
            }
        } else {
            unlink(askHead, askTail, idx, o);
            askQty[idx] -= o.qty;
            if (askHead[idx] == null) {
                askBits.clear(idx);
                if (idx == bestAskIdx) { bestAskIdx = askBits.lowestSetAtOrAbove(idx + 1); }
            }
        }
    }

    private void freeRecord(Order o) {
        orderIndex.remove(o.id);
        handleSlots[o.handle] = null;
        freeHandles.push(o.handle);
    }

    @Override
    public boolean cancelOrder(long orderId) {
        Order o = orderIndex.get(orderId);
        if (o == null) {
            return false;
        }
        detach(o);
        freeRecord(o);
        return true;
    }

    @Override
    public boolean cancelByHandle(long handle) {
        Order o = handleSlots[(int) handle];
        if (o == null) {
            return false;
        }
        detach(o);
        freeRecord(o);
        return true;
    }

    private boolean reduceQtyInternal(Order o, long qty) {
        long dec = Math.min(qty, o.qty);
        o.qty -= dec;
        int idx = o.priceIndex;
        (o.isBid ? bidQty : askQty)[idx] -= dec;
        if (o.qty <= 0) {
            detach(o);
            freeRecord(o);
        }
        return true;
    }

    @Override
    public boolean reduceQty(long orderId, long qty) {
        Order o = orderIndex.get(orderId);
        return o != null && reduceQtyInternal(o, qty);
    }

    @Override
    public boolean reduceQtyByHandle(long handle, long qty) {
        Order o = handleSlots[(int) handle];
        return o != null && reduceQtyInternal(o, qty);
    }

    private boolean increaseQtyInternal(Order o, long qty) {
        o.qty += qty;
        (o.isBid ? bidQty : askQty)[o.priceIndex] += qty;
        return true;
    }

    @Override
    public boolean increaseQuantity(long orderId, long qty) {
        Order o = orderIndex.get(orderId);
        return o != null && increaseQtyInternal(o, qty);
    }

    @Override
    public boolean increaseQuantityByHandle(long handle, long qty) {
        Order o = handleSlots[(int) handle];
        return o != null && increaseQtyInternal(o, qty);
    }

    /**
     * Move a still-live order to a new price/qty slot in place; orderIndex/handle untouched.
     */
    private void relocate(Order o, long newPrice, long newQty) {
        detach(o);
        int newIdx = cfg.priceToIndex(newPrice);
        o.priceIndex = newIdx;
        o.qty = newQty;
        if (o.isBid) {
            boolean wasEmpty = bidHead[newIdx] == null;
            appendTo(bidHead, bidTail, newIdx, o);
            bidQty[newIdx] += newQty;
            if (wasEmpty) { bidBits.set(newIdx); }
            if (bestBidIdx == -1 || newIdx > bestBidIdx) { bestBidIdx = newIdx; }
        } else {
            boolean wasEmpty = askHead[newIdx] == null;
            appendTo(askHead, askTail, newIdx, o);
            askQty[newIdx] += newQty;
            if (wasEmpty) { askBits.set(newIdx); }
            if (bestAskIdx == -1 || newIdx < bestAskIdx) { bestAskIdx = newIdx; }
        }
    }

    @Override
    public boolean modifyOrder(long orderId, long newPrice, long newQty) {
        Order o = orderIndex.get(orderId);
        if (o == null) {
            return false;
        }
        relocate(o, newPrice, newQty);
        return true;
    }

    @Override
    public boolean modifyByHandle(long handle, long newPrice, long newQty) {
        Order o = handleSlots[(int) handle];
        if (o == null) {
            return false;
        }
        relocate(o, newPrice, newQty);
        return true;
    }

    @Override
    public long bestBidPrice() {
        return bestBidIdx == -1 ? NO_PRICE : cfg.indexToPrice(bestBidIdx);
    }

    @Override
    public long bestAskPrice() {
        return bestAskIdx == -1 ? NO_PRICE : cfg.indexToPrice(bestAskIdx);
    }

    @Override
    public long bestBidQty() {
        return bestBidIdx == -1 ? 0 : bidQty[bestBidIdx];
    }

    @Override
    public long bestAskQty() {
        return bestAskIdx == -1 ? 0 : askQty[bestAskIdx];
    }

    @Override
    public long qtyAtPrice(boolean isBid, long price) {
        int idx = cfg.priceToIndex(price);
        if (idx < 0 || idx >= levels) { return 0; }
        return isBid ? bidQty[idx] : askQty[idx];
    }

    @Override
    public int topLevels(boolean isBid, int maxLevels, long[] outPrices, long[] outQtys) {
        TwoLevelBitSet bits = isBid ? bidBits : askBits;
        long[] qtyArr = isBid ? bidQty : askQty;
        int idx = isBid ? bestBidIdx : bestAskIdx;
        int n = 0;
        while (idx != -1 && n < maxLevels) {
            outPrices[n] = cfg.indexToPrice(idx);
            outQtys[n] = qtyArr[idx];
            n++;
            idx = isBid ? bits.highestSetAtOrBelow(idx - 1) : bits.lowestSetAtOrAbove(idx + 1);
        }
        return n;
    }

    @Override
    public int orderCount() {
        return orderIndex.size();
    }

    @Override
    public void clear() {
        Arrays.fill(bidHead, null);
        Arrays.fill(bidTail, null);
        Arrays.fill(askHead, null);
        Arrays.fill(askTail, null);
        Arrays.fill(bidQty, 0);
        Arrays.fill(askQty, 0);
        bidBits.clearAll();
        askBits.clearAll();
        orderIndex.clear();
        Arrays.fill(handleSlots, null);
        freeHandles.clear();
        nextFreeHandle = 0;
        bestBidIdx = -1;
        bestAskIdx = -1;
    }
}
