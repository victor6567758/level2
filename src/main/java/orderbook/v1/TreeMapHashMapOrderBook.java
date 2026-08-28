package orderbook.v1;

import gnu.trove.stack.array.TIntArrayStack;
import orderbook.L2OrderBook;

import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.TreeMap;

public final class TreeMapHashMapOrderBook implements L2OrderBook {

    private static final class Order {
        final long orderId;
        final boolean isBid;
        long price;
        long qty;
        final int handle;

        Order(long orderId, boolean isBid, long price, long qty, int handle) {
            this.orderId = orderId;
            this.isBid = isBid;
            this.price = price;
            this.qty = qty;
            this.handle = handle;
        }
    }

    private final TreeMap<Long, Long> bids = new TreeMap<>(java.util.Comparator.reverseOrder());
    private final TreeMap<Long, Long> asks = new TreeMap<>();
    private final Map<Long, Order> orders;

    private Order[] handleSlots;
    private int nextFreeHandle = 0;
    private final TIntArrayStack freeHandles;

    public TreeMapHashMapOrderBook(int maxOrders) {
        this.orders = new HashMap<>(Math.max(16, (int) (maxOrders / 0.75f) + 1));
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

    @Override
    public void addOrder(long orderId, boolean isBid, long price, long qty) {
        addOrderReturningHandle(orderId, isBid, price, qty);
    }

    @Override
    public long addOrderReturningHandle(long orderId, boolean isBid, long price, long qty) {
        int handle = allocateHandle();
        Order rec = new Order(orderId, isBid, price, qty, handle);
        handleSlots[handle] = rec;
        orders.put(orderId, rec);
        (isBid ? bids : asks).merge(price, qty, Long::sum);
        return handle;
    }

    @Override
    public long handleForOrderId(long orderId) {
        Order rec = orders.get(orderId);
        return rec == null ? INVALID_HANDLE : rec.handle;
    }

    private void removeFromLevel(Order rec) {
        TreeMap<Long, Long> side = rec.isBid ? bids : asks;
        side.compute(rec.price, (p, q) -> {
            long remaining = (q == null ? 0 : q) - rec.qty;
            return remaining <= 0 ? null : remaining;
        });
    }

    private void freeRecord(Order rec) {
        orders.remove(rec.orderId);
        handleSlots[rec.handle] = null;
        freeHandles.push(rec.handle);
    }

    @Override
    public boolean cancelOrder(long orderId) {
        Order rec = orders.get(orderId);
        if (rec == null) {
            return false;
        }
        removeFromLevel(rec);
        freeRecord(rec);
        return true;
    }

    @Override
    public boolean cancelByHandle(long handle) {
        Order rec = handleSlots[(int) handle];
        if (rec == null) {
            return false;
        }
        removeFromLevel(rec);
        freeRecord(rec);
        return true;
    }

    private boolean reduceQtyInternal(Order rec, long qty) {
        long dec = Math.min(qty, rec.qty);
        rec.qty -= dec;
        TreeMap<Long, Long> side = rec.isBid ? bids : asks;
        side.compute(rec.price, (p, levelQty) -> {
            long remaining = (levelQty == null ? 0 : levelQty) - dec;
            return remaining <= 0 ? null : remaining;
        });
        if (rec.qty <= 0) {
            freeRecord(rec);
        }
        return true;
    }

    @Override
    public boolean reduceQty(long orderId, long qty) {
        Order rec = orders.get(orderId);
        return rec != null && reduceQtyInternal(rec, qty);
    }

    @Override
    public boolean reduceQtyByHandle(long handle, long qty) {
        Order rec = handleSlots[(int) handle];
        return rec != null && reduceQtyInternal(rec, qty);
    }

    private boolean increaseQtyInternal(Order rec, long qty) {
        rec.qty += qty;
        (rec.isBid ? bids : asks).merge(rec.price, qty, Long::sum);
        return true;
    }

    @Override
    public boolean increaseQuantity(long orderId, long qty) {
        Order rec = orders.get(orderId);
        return rec != null && increaseQtyInternal(rec, qty);
    }

    @Override
    public boolean increaseQuantityByHandle(long handle, long qty) {
        Order rec = handleSlots[(int) handle];
        return rec != null && increaseQtyInternal(rec, qty);
    }

    /**
     * Move a still-live order to a new price/qty in place, without touching the orderId index.
     */
    private void relocate(Order rec, long newPrice, long newQty) {
        removeFromLevel(rec);
        rec.price = newPrice;
        rec.qty = newQty;
        (rec.isBid ? bids : asks).merge(newPrice, newQty, Long::sum);
    }

    @Override
    public boolean modifyOrder(long orderId, long newPrice, long newQty) {
        Order rec = orders.get(orderId);
        if (rec == null) {
            return false;
        }
        relocate(rec, newPrice, newQty);
        return true;
    }

    @Override
    public boolean modifyByHandle(long handle, long newPrice, long newQty) {
        Order rec = handleSlots[(int) handle];
        if (rec == null) {
            return false;
        }
        relocate(rec, newPrice, newQty);
        return true;
    }

    @Override
    public long bestBidPrice() {
        Map.Entry<Long, Long> e = bids.firstEntry();
        return e == null ? NO_PRICE : e.getKey();
    }

    @Override
    public long bestAskPrice() {
        Map.Entry<Long, Long> e = asks.firstEntry();
        return e == null ? NO_PRICE : e.getKey();
    }

    @Override
    public long bestBidQty() {
        Long v = bids.firstEntry() == null ? null : bids.firstEntry().getValue();
        return v == null ? 0 : v;
    }

    @Override
    public long bestAskQty() {
        Long v = asks.firstEntry() == null ? null : asks.firstEntry().getValue();
        return v == null ? 0 : v;
    }

    @Override
    public long qtyAtPrice(boolean isBid, long price) {
        Long v = (isBid ? bids : asks).get(price);
        return v == null ? 0 : v;
    }

    @Override
    public int topLevels(boolean isBid, int maxLevels, long[] outPrices, long[] outQtys) {
        TreeMap<Long, Long> side = isBid ? bids : asks;
        int n = 0;
        for (Map.Entry<Long, Long> e : side.entrySet()) {
            if (n >= maxLevels) { break; }
            outPrices[n] = e.getKey();
            outQtys[n] = e.getValue();
            n++;
        }
        return n;
    }

    @Override
    public int orderCount() {
        return orders.size();
    }

    @Override
    public void clear() {
        bids.clear();
        asks.clear();
        orders.clear();
        Arrays.fill(handleSlots, null);
        freeHandles.clear();
        nextFreeHandle = 0;
    }
}
