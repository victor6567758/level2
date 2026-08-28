package orderbook.v5;

import orderbook.L2OrderBook;
import orderbook.OrderBookConfig;
import orderbook.util.TwoLevelBitSet;
import gnu.trove.map.hash.TLongIntHashMap;

import java.util.Arrays;


public class BitmapPrimitiveArrayOrderBook implements L2OrderBook {

    /**
     * Sentinel returned by Trove for a missing key, matching INVALID_HANDLE.
     */
    private static final int MISSING = -1;

    private final OrderBookConfig cfg;
    private final int levels;

    // --- per-level state, indexed by price index ---
    private final int[] bidLevelHead, askLevelHead; // slot index or -1
    private final long[] bidQty, askQty;
    private final TwoLevelBitSet bidBits, askBits;

    // --- per-order-slot state (struct of arrays) ---
    private int capacity;
    private long[] slotOrderId;
    private long[] slotQty;
    private int[] slotPriceIdx;
    private boolean[] slotIsBid;
    private int[] slotNext;
    private int[] slotPrev;
    private boolean[] slotLive;
    private int nextFreeSlot = 0;

    private final TLongIntHashMap orderIndex;

    private int bestBidIdx = -1;
    private int bestAskIdx = -1;

    public BitmapPrimitiveArrayOrderBook(OrderBookConfig cfg) {
        this.cfg = cfg;
        this.levels = cfg.priceLevels();
        bidLevelHead = new int[levels];
        askLevelHead = new int[levels];
        Arrays.fill(bidLevelHead, -1);
        Arrays.fill(askLevelHead, -1);
        bidQty = new long[levels];
        askQty = new long[levels];
        bidBits = new TwoLevelBitSet(levels);
        askBits = new TwoLevelBitSet(levels);

        capacity = Math.max(16, cfg.maxOrders);
        allocateSlotArrays(capacity);
        orderIndex = new TLongIntHashMap(Math.max(16, cfg.maxOrders), 0.5f, Long.MIN_VALUE, MISSING);
    }


    @Override
    public void addOrder(long orderId, boolean isBid, long price, long qty) {
        addOrderReturningHandle(orderId, isBid, price, qty);
    }

    @Override
    public long addOrderReturningHandle(long orderId, boolean isBid, long price, long qty) {
        int idx = cfg.priceToIndex(price);
        int slot = allocateSlot();
        slotOrderId[slot] = orderId;
        slotQty[slot] = qty;
        slotPriceIdx[slot] = idx;
        slotIsBid[slot] = isBid;
        slotLive[slot] = true;
        linkIntoLevel(isBid, idx, slot);
        orderIndex.put(orderId, slot);
        return slot;
    }

    @Override
    public long handleForOrderId(long orderId) {
        int slot = orderIndex.get(orderId);
        return slot == MISSING ? INVALID_HANDLE : slot;
    }

    @Override
    public boolean cancelOrder(long orderId) {
        int slot = orderIndex.remove(orderId);
        if (slot == MISSING) {
            return false;
        }
        detachSlot(slot);
        slotLive[slot] = false;
        releaseSlot(slot);
        return true;
    }

    @Override
    public boolean cancelByHandle(long handle) {
        if (!isLiveHandle(handle)) {
            return false;
        }
        int slot = (int) handle;
        orderIndex.remove(slotOrderId[slot]);
        detachSlot(slot);
        slotLive[slot] = false;
        releaseSlot(slot);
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
    public boolean reduceQty(long orderId, long qty) {
        int handle = orderIndex.get(orderId);
        return handle != MISSING && reduceQtyInternal(handle, qty);
    }

    @Override
    public boolean reduceQtyByHandle(long handle, long qty) {
        if (!isLiveHandle(handle)) {
            return false;
        }
        return reduceQtyInternal((int) handle, qty);
    }

    @Override
    public boolean increaseQuantity(long orderId, long qty) {
        int handle = orderIndex.get(orderId);
        return handle != MISSING && increaseQtyInternal(handle, qty);
    }

    @Override
    public boolean increaseQuantityByHandle(long handle, long qty) {
        if (!isLiveHandle(handle)) {
            return false;
        }
        return increaseQtyInternal((int) handle, qty);
    }


    @Override
    public boolean modifyOrder(long orderId, long newPrice, long newQty) {
        int slot = orderIndex.get(orderId);
        if (slot == MISSING) {
            return false;
        }
        relocate(slot, newPrice, newQty);
        return true;
    }

    @Override
    public boolean modifyByHandle(long handle, long newPrice, long newQty) {
        if (!isLiveHandle(handle)) {
            return false;
        }
        relocate((int) handle, newPrice, newQty);
        return true;
    }

    @Override
    public int orderCount() {
        return orderIndex.size();
    }

    @Override
    public void clear() {
        Arrays.fill(bidLevelHead, -1);
        Arrays.fill(askLevelHead, -1);
        Arrays.fill(bidQty, 0);
        Arrays.fill(askQty, 0);
        bidBits.clearAll();
        askBits.clearAll();
        orderIndex.clear();
        Arrays.fill(slotLive, false);
        nextFreeSlot = 0;
        bestBidIdx = -1;
        bestAskIdx = -1;
    }

    /**
     * Allocate the next free slot row. Subclass hook point for V6's pooled version.
     */
    protected int allocateSlot() {
        growSlotArraysIfNeeded();
        return nextFreeSlot++;
    }

    /**
     * No-op here (no recycling); V6 overrides to return the slot to its free list.
     */
    protected void releaseSlot(int slot) {
        // intentionally empty in V5
    }

    private boolean isLiveHandle(long handle) {
        int slot = (int) handle;
        return slot >= 0 && slot < nextFreeSlot && slotLive[slot];
    }

    private boolean reduceQtyInternal(int slot, long qty) {
        long dec = Math.min(qty, slotQty[slot]);
        slotQty[slot] -= dec;
        int idx = slotPriceIdx[slot];
        (slotIsBid[slot] ? bidQty : askQty)[idx] -= dec;
        if (slotQty[slot] <= 0) {
            orderIndex.remove(slotOrderId[slot]);
            detachSlot(slot);
            slotLive[slot] = false;
            releaseSlot(slot);
        }
        return true;
    }

    private boolean increaseQtyInternal(int slot, long qty) {
        slotQty[slot] += qty;
        int idx = slotPriceIdx[slot];
        (slotIsBid[slot] ? bidQty : askQty)[idx] += qty;
        return true;
    }

    /**
     * Move a still-live slot to a new price/qty level in place; orderIndex untouched.
     */
    private void relocate(int slot, long newPrice, long newQty) {
        detachSlot(slot);
        int newIdx = cfg.priceToIndex(newPrice);
        slotPriceIdx[slot] = newIdx;
        slotQty[slot] = newQty;
        linkIntoLevel(slotIsBid[slot], newIdx, slot);
    }

    private void allocateSlotArrays(int cap) {
        slotOrderId = new long[cap];
        slotQty = new long[cap];
        slotPriceIdx = new int[cap];
        slotIsBid = new boolean[cap];
        slotNext = new int[cap];
        slotPrev = new int[cap];
        slotLive = new boolean[cap];
    }

    private void growSlotArraysIfNeeded() {
        if (nextFreeSlot < capacity) { return; }
        int newCap = capacity * 2;
        slotOrderId = Arrays.copyOf(slotOrderId, newCap);
        slotQty = Arrays.copyOf(slotQty, newCap);
        slotPriceIdx = Arrays.copyOf(slotPriceIdx, newCap);
        slotIsBid = Arrays.copyOf(slotIsBid, newCap);
        slotNext = Arrays.copyOf(slotNext, newCap);
        slotPrev = Arrays.copyOf(slotPrev, newCap);
        slotLive = Arrays.copyOf(slotLive, newCap);
        capacity = newCap;
    }


    private void linkIntoLevel(boolean isBid, int idx, int slot) {
        int[] levelHead = isBid ? bidLevelHead : askLevelHead;
        long[] qtyArr = isBid ? bidQty : askQty;
        TwoLevelBitSet bits = isBid ? bidBits : askBits;

        int oldHead = levelHead[idx];
        boolean wasEmpty = oldHead == -1;
        slotNext[slot] = oldHead;
        slotPrev[slot] = -1;
        if (oldHead != -1) { slotPrev[oldHead] = slot; }
        levelHead[idx] = slot;
        qtyArr[idx] += slotQty[slot];
        if (wasEmpty) { bits.set(idx); }

        if (isBid) {
            if (bestBidIdx == -1 || idx > bestBidIdx) { bestBidIdx = idx; }
        } else {
            if (bestAskIdx == -1 || idx < bestAskIdx) { bestAskIdx = idx; }
        }
    }

    /**
     * Unlink `slot` from its current level's list, adjusting qty/bitmap/best-index. Slot row itself untouched.
     */
    private void detachSlot(int slot) {
        int idx = slotPriceIdx[slot];
        boolean isBid = slotIsBid[slot];
        int[] levelHead = isBid ? bidLevelHead : askLevelHead;
        long[] qtyArr = isBid ? bidQty : askQty;
        TwoLevelBitSet bits = isBid ? bidBits : askBits;

        int prev = slotPrev[slot];
        int next = slotNext[slot];
        if (prev != -1) { slotNext[prev] = next; } else { levelHead[idx] = next; }
        if (next != -1) { slotPrev[next] = prev; }
        qtyArr[idx] -= slotQty[slot];

        if (levelHead[idx] == -1) {
            bits.clear(idx);
            if (isBid && idx == bestBidIdx) {
                bestBidIdx = bidBits.highestSetAtOrBelow(idx - 1);
            } else if (!isBid && idx == bestAskIdx) {
                bestAskIdx = askBits.lowestSetAtOrAbove(idx + 1);
            }
        }
    }

}
