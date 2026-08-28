package orderbook.v2;

import gnu.trove.stack.array.TIntArrayStack;
import orderbook.L2OrderBook;

import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.TreeMap;

public final class TreeMapIntrusiveOrderBook implements L2OrderBook {

    private static final class Order {
        /**
         * Identity, side and handle never change after construction.
         */
        private final long id;
        private final boolean isBid;
        private final int handle;

        /**
         * Price and qty change on reduce/modify (relocate).
         */
        private long price;
        private long qty;

        /**
         * Intrusive list pointers and level back-reference, maintained by link/unlink.
         */
        private Order prev, next;
        private PriceLevel level;

        Order(long id, boolean isBid, long price, long qty, int handle) {
            this.id = id;
            this.isBid = isBid;
            this.price = price;
            this.qty = qty;
            this.handle = handle;
        }
    }

    private static final class PriceLevel {
        private long totalQty;
        private Order head, tail;

        PriceLevel() {
        }

        void append(Order o) {
            o.level = this;
            o.prev = tail;
            o.next = null;
            if (tail != null) { tail.next = o; } else { head = o; }
            tail = o;
            totalQty += o.qty;
        }

        void unlink(Order o) {
            if (o.prev != null) { o.prev.next = o.next; } else { head = o.next; }
            if (o.next != null) { o.next.prev = o.prev; } else { tail = o.prev; }
            o.prev = o.next = null;
            totalQty -= o.qty;
        }

        boolean isEmpty() {
            return head == null;
        }
    }

    private final TreeMap<Long, PriceLevel> bids = new TreeMap<>(java.util.Comparator.reverseOrder());
    private final TreeMap<Long, PriceLevel> asks = new TreeMap<>();
    private final Map<Long, Order> orderIndex;

    private Order[] handleSlots;
    private int nextFreeHandle = 0;
    private final TIntArrayStack freeHandles;

    public TreeMapIntrusiveOrderBook(int maxOrders) {
        this.orderIndex = new HashMap<>(Math.max(16, (int) (maxOrders / 0.75f) + 1));
        this.handleSlots = new Order[Math.max(16, maxOrders)];
        this.freeHandles = new TIntArrayStack(Math.max(16, maxOrders / 4));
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

    private PriceLevel levelFor(boolean isBid, long price) {
        TreeMap<Long, PriceLevel> side = isBid ? bids : asks;
        return side.computeIfAbsent(price, l -> new PriceLevel());
    }

    @Override
    public void addOrder(long orderId, boolean isBid, long price, long qty) {
        addOrderReturningHandle(orderId, isBid, price, qty);
    }

    @Override
    public long addOrderReturningHandle(long orderId, boolean isBid, long price, long qty) {
        Order o = new Order(orderId, isBid, price, qty, allocateHandle());
        levelFor(isBid, price).append(o);
        handleSlots[o.handle] = o;
        orderIndex.put(orderId, o);
        return o.handle;
    }

    @Override
    public long handleForOrderId(long orderId) {
        Order o = orderIndex.get(orderId);
        return o == null ? INVALID_HANDLE : o.handle;
    }

    private void removeOrder(Order o) {
        PriceLevel level = o.level;
        level.unlink(o);
        if (level.isEmpty()) {
            (o.isBid ? bids : asks).remove(o.price);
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

    private boolean reduceQtyInternal(Order o, long qty) {
        long dec = Math.min(qty, o.qty);
        o.qty -= dec;
        o.level.totalQty -= dec;
        if (o.qty <= 0) {
            PriceLevel level = o.level;
            level.unlink(o); // o.qty is already 0; this just detaches it from the list
            if (level.isEmpty()) {
                (o.isBid ? bids : asks).remove(o.price);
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
        o.level.totalQty += qty;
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
     * Move a still-live order to a new price/qty level in place; orderIndex/handle untouched.
     */
    private void relocate(Order o, long newPrice, long newQty) {
        PriceLevel oldLevel = o.level;
        oldLevel.unlink(o);
        if (oldLevel.isEmpty()) {
            (o.isBid ? bids : asks).remove(o.price);
        }
        o.price = newPrice;
        o.qty = newQty;
        levelFor(o.isBid, newPrice).append(o);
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
        Map.Entry<Long, PriceLevel> e = bids.firstEntry();
        return e == null ? NO_PRICE : e.getKey();
    }

    @Override
    public long bestAskPrice() {
        Map.Entry<Long, PriceLevel> e = asks.firstEntry();
        return e == null ? NO_PRICE : e.getKey();
    }

    @Override
    public long bestBidQty() {
        PriceLevel lvl = bids.isEmpty() ? null : bids.firstEntry().getValue();
        return lvl == null ? 0 : lvl.totalQty;
    }

    @Override
    public long bestAskQty() {
        PriceLevel lvl = asks.isEmpty() ? null : asks.firstEntry().getValue();
        return lvl == null ? 0 : lvl.totalQty;
    }

    @Override
    public long qtyAtPrice(boolean isBid, long price) {
        PriceLevel lvl = (isBid ? bids : asks).get(price);
        return lvl == null ? 0 : lvl.totalQty;
    }

    @Override
    public int topLevels(boolean isBid, int maxLevels, long[] outPrices, long[] outQtys) {
        TreeMap<Long, PriceLevel> side = isBid ? bids : asks;
        int n = 0;
        for (Map.Entry<Long, PriceLevel> e : side.entrySet()) {
            if (n >= maxLevels) { break; }
            outPrices[n] = e.getKey();
            outQtys[n] = e.getValue().totalQty;
            n++;
        }
        return n;
    }

    @Override
    public int orderCount() {
        return orderIndex.size();
    }

    @Override
    public void clear() {
        bids.clear();
        asks.clear();
        orderIndex.clear();
        Arrays.fill(handleSlots, null);
        freeHandles.clear();
        nextFreeHandle = 0;
    }
}
