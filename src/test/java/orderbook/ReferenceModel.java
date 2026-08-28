package orderbook;

import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.TreeMap;

final class ReferenceModel implements L2OrderBook {
    final TreeMap<Long, Long> bids = new TreeMap<>(java.util.Comparator.reverseOrder());
    final TreeMap<Long, Long> asks = new TreeMap<>();
    final Map<Long, long[]> orders = new HashMap<>(); // id -> {price, qty, isBid(1/0)}

    @Override
    public void addOrder(long id, boolean isBid, long price, long qty) {
        orders.put(id, new long[]{price, qty, isBid ? 1 : 0});
        (isBid ? bids : asks).merge(price, qty, Long::sum);
    }

    @Override
    public long addOrderReturningHandle(long orderId, boolean isBid, long price, long qty) {
        addOrder(orderId, isBid, price, qty);
        return orderId;
    }

    @Override
    public long handleForOrderId(long orderId) {
        return orders.containsKey(orderId) ? orderId : INVALID_HANDLE;
    }

    @Override
    public boolean cancelOrder(long id) {
        long[] rec = orders.remove(id);
        if (rec == null) {
            return false;
        }
        removeFromLevel(rec[2] == 1 ? bids : asks, rec[0], rec[1]);
        return true;
    }

    @Override
    public boolean cancelByHandle(long handle) {
        return cancelOrder(handle); // handle == orderId in this model
    }

    @Override
    public boolean reduceQty(long id, long qty) {
        long[] rec = orders.get(id);
        if (rec == null) {
            return false;
        }
        long dec = Math.min(qty, rec[1]);
        rec[1] -= dec;
        removeFromLevel(rec[2] == 1 ? bids : asks, rec[0], dec);
        if (rec[1] <= 0) {
            orders.remove(id);
        }
        return true;
    }

    @Override
    public boolean reduceQtyByHandle(long handle, long qty) {
        return reduceQty(handle, qty);
    }

    @Override
    public boolean increaseQuantity(long id, long qty) {
        long[] rec = orders.get(id);
        if (rec == null) {
            return false;
        }
        rec[1] += qty;
        (rec[2] == 1 ? bids : asks).merge(rec[0], qty, Long::sum);
        return true;
    }

    @Override
    public boolean increaseQuantityByHandle(long handle, long qty) {
        return increaseQuantity(handle, qty);
    }

    @Override
    public boolean modifyOrder(long id, long newPrice, long newQty) {
        long[] rec = orders.get(id);
        if (rec == null) {
            return false;
        }
        boolean isBid = rec[2] == 1;
        cancelOrder(id);
        addOrder(id, isBid, newPrice, newQty);
        return true;
    }

    @Override
    public boolean modifyByHandle(long handle, long newPrice, long newQty) {
        return modifyOrder(handle, newPrice, newQty);
    }

    @Override
    public long bestBidPrice() {
        return bids.isEmpty() ? NO_PRICE : bids.firstKey();
    }

    @Override
    public long bestAskPrice() {
        return asks.isEmpty() ? NO_PRICE : asks.firstKey();
    }

    @Override
    public long bestBidQty() {
        return bids.isEmpty() ? 0 : bids.firstEntry().getValue();
    }

    @Override
    public long bestAskQty() {
        return asks.isEmpty() ? 0 : asks.firstEntry().getValue();
    }

    @Override
    public long qtyAtPrice(boolean isBid, long price) {
        return (isBid ? bids : asks).getOrDefault(price, 0L);
    }

    @Override
    public int topLevels(boolean isBid, int maxLevels, long[] outPrices, long[] outQtys) {
        int i = 0;
        for (Map.Entry<Long, Long> e : (isBid ? bids : asks).entrySet()) {
            if (i >= maxLevels) {
                break;
            }
            outPrices[i] = e.getKey();
            outQtys[i] = e.getValue();
            i++;
        }
        return i;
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
    }


    private static void removeFromLevel(TreeMap<Long, Long> side, long price, long dec) {
        side.compute(price, (p, q) -> {
            long r = (q == null ? 0 : q) - dec;
            return r <= 0 ? null : r;
        });
    }



}
