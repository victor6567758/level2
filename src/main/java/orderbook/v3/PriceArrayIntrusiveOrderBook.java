package orderbook.v3;

import gnu.trove.stack.array.TIntArrayStack;
import orderbook.L2OrderBook;
import orderbook.OrderBookConfig;

import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;

public final class PriceArrayIntrusiveOrderBook implements L2OrderBook {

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
    private final Order[] bidHead, bidTail;
    private final Order[] askHead, askTail;
    private final long[] bidQty, askQty;
    private final Map<Long, Order> orderIndex;

    private Order[] handleSlots;
    private int nextFreeHandle = 0;
    private final TIntArrayStack freeHandles;

    private int bestBidIdx = -1; // -1 == none
    private int bestAskIdx = -1;

    public PriceArrayIntrusiveOrderBook(OrderBookConfig cfg) {
        this.cfg = cfg;
        int n = cfg.priceLevels();
        bidHead = new Order[n];
        bidTail = new Order[n];
        askHead = new Order[n];
        askTail = new Order[n];
        bidQty = new long[n];
        askQty = new long[n];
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
            appendTo(bidHead, bidTail, idx, o);
            bidQty[idx] += qty;
            if (bestBidIdx == -1 || idx > bestBidIdx) { bestBidIdx = idx; }
        } else {
            appendTo(askHead, askTail, idx, o);
            askQty[idx] += qty;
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

    private void removeOrder(Order o) {
        int idx = o.priceIndex;
        if (o.isBid) {
            unlink(bidHead, bidTail, idx, o);
            bidQty[idx] -= o.qty;
            if (bidHead[idx] == null && idx == bestBidIdx) {
                bestBidIdx = scanDown(bidHead, idx);
            }
        } else {
            unlink(askHead, askTail, idx, o);
            askQty[idx] -= o.qty;
            if (askHead[idx] == null && idx == bestAskIdx) {
                bestAskIdx = scanUp(askHead, idx);
            }
        }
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
        removeOrder(o);
        return true;
    }

    @Override
    public boolean cancelByHandle(long handle) {
        Order o = handleSlots[(int) handle];
        if (o == null) {
            return false;
        }
        removeOrder(o);
        return true;
    }

    private static void unlink(Order[] heads, Order[] tails, int idx, Order o) {
        if (o.prev != null) { o.prev.next = o.next; } else { heads[idx] = o.next; }
        if (o.next != null) { o.next.prev = o.prev; } else { tails[idx] = o.prev; }
    }

    /**
     * Scan towards worse bid prices (decreasing index) for the next occupied level.
     */
    private static int scanDown(Order[] heads, int from) {
        for (int i = from - 1; i >= 0; i--) {
            if (heads[i] != null) { return i; }
        }
        return -1;
    }

    /**
     * Scan towards worse ask prices (increasing index) for the next occupied level.
     */
    private static int scanUp(Order[] heads, int from) {
        for (int i = from + 1; i < heads.length; i++) {
            if (heads[i] != null) { return i; }
        }
        return -1;
    }

    private boolean reduceQtyInternal(Order o, long qty) {
        long dec = Math.min(qty, o.qty);
        o.qty -= dec;
        int idx = o.priceIndex;
        (o.isBid ? bidQty : askQty)[idx] -= dec;
        if (o.qty <= 0) {
            if (o.isBid) {
                unlink(bidHead, bidTail, idx, o);
                if (bidHead[idx] == null && idx == bestBidIdx) {
                    bestBidIdx = scanDown(bidHead, idx);
                }
            } else {
                unlink(askHead, askTail, idx, o);
                if (askHead[idx] == null && idx == bestAskIdx) {
                    bestAskIdx = scanUp(askHead, idx);
                }
            }
            orderIndex.remove(o.id);
            handleSlots[o.handle] = null;
            freeHandles.push(o.handle);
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
     * Move a still-live order to a new price/qty array slot in place; orderIndex/handle untouched.
     */
    private void relocate(Order o, long newPrice, long newQty) {
        int oldIdx = o.priceIndex;
        if (o.isBid) {
            unlink(bidHead, bidTail, oldIdx, o);
            bidQty[oldIdx] -= o.qty;
            if (bidHead[oldIdx] == null && oldIdx == bestBidIdx) {
                bestBidIdx = scanDown(bidHead, oldIdx);
            }
        } else {
            unlink(askHead, askTail, oldIdx, o);
            askQty[oldIdx] -= o.qty;
            if (askHead[oldIdx] == null && oldIdx == bestAskIdx) {
                bestAskIdx = scanUp(askHead, oldIdx);
            }
        }

        int newIdx = cfg.priceToIndex(newPrice);
        o.priceIndex = newIdx;
        o.qty = newQty;
        if (o.isBid) {
            appendTo(bidHead, bidTail, newIdx, o);
            bidQty[newIdx] += newQty;
            if (bestBidIdx == -1 || newIdx > bestBidIdx) { bestBidIdx = newIdx; }
        } else {
            appendTo(askHead, askTail, newIdx, o);
            askQty[newIdx] += newQty;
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
        if (idx < 0 || idx >= cfg.priceLevels()) { return 0; }
        return isBid ? bidQty[idx] : askQty[idx];
    }

    @Override
    public int topLevels(boolean isBid, int maxLevels, long[] outPrices, long[] outQtys) {
        Order[] heads = isBid ? bidHead : askHead;
        long[] qtyArr = isBid ? bidQty : askQty;
        int start = isBid ? bestBidIdx : bestAskIdx;
        int n = 0;
        if (start == -1) { return 0; }
        if (isBid) {
            for (int i = start; i >= 0 && n < maxLevels; i--) {
                if (heads[i] != null) {
                    outPrices[n] = cfg.indexToPrice(i);
                    outQtys[n] = qtyArr[i];
                    n++;
                }
            }
        } else {
            for (int i = start; i < heads.length && n < maxLevels; i++) {
                if (heads[i] != null) {
                    outPrices[n] = cfg.indexToPrice(i);
                    outQtys[n] = qtyArr[i];
                    n++;
                }
            }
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
        orderIndex.clear();
        Arrays.fill(handleSlots, null);
        freeHandles.clear();
        nextFreeHandle = 0;
        bestBidIdx = -1;
        bestAskIdx = -1;
    }
}