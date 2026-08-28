package orderbook.v7;

import orderbook.L2OrderBook;
import orderbook.OrderBookConfig;
import gnu.trove.map.hash.TLongIntHashMap;
import gnu.trove.stack.array.TIntArrayStack;
import orderbook.util.TwoLevelBitSet;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

public final class OffHeapOrderBook implements L2OrderBook, AutoCloseable {

    private final OrderBookConfig cfg;
    private final int levels;

    private final Arena arena;

    private final MemorySegment bidLevelHead, askLevelHead; // int per level
    private final MemorySegment bidQty, askQty;             // long per level
    private final TwoLevelBitSet bidBits, askBits;           // on-heap; see class javadoc

    private final MemorySegment slotOrderId; // long
    private final MemorySegment slotQty;     // long
    private final MemorySegment slotPriceIdx; // int
    private final MemorySegment slotIsBid;    // byte (0/1)
    private final MemorySegment slotNext;     // int
    private final MemorySegment slotPrev;     // int
    private final MemorySegment slotLive;     // byte (0/1)

    private int nextFreeSlot = 0;
    private final TIntArrayStack freeSlots;
    private final TLongIntHashMap orderIndex;
    private static final int MISSING = -1; // Trove sentinel, matches INVALID_HANDLE semantics

    private int bestBidIdx = -1;
    private int bestAskIdx = -1;

    public OffHeapOrderBook(OrderBookConfig cfg) {
        this.cfg = cfg;
        this.levels = cfg.priceLevels();
        int capacity = Math.max(1, cfg.maxOrders);
        this.arena = Arena.ofConfined();

        bidLevelHead = allocInt(levels, -1);
        askLevelHead = allocInt(levels, -1);
        bidQty = allocLong(levels, 0);
        askQty = allocLong(levels, 0);
        bidBits = new TwoLevelBitSet(levels);
        askBits = new TwoLevelBitSet(levels);

        slotOrderId = arena.allocate(ValueLayout.JAVA_LONG, capacity);
        slotQty = arena.allocate(ValueLayout.JAVA_LONG, capacity);
        slotPriceIdx = arena.allocate(ValueLayout.JAVA_INT, capacity);
        slotIsBid = arena.allocate(capacity);
        slotNext = arena.allocate(ValueLayout.JAVA_INT, capacity);
        slotPrev = arena.allocate(ValueLayout.JAVA_INT, capacity);
        slotLive = arena.allocate(capacity); // zero-initialized by the arena -> all false

        freeSlots = new TIntArrayStack(Math.max(16, capacity / 4));
        orderIndex = new TLongIntHashMap(Math.max(16, capacity), 0.5f, Long.MIN_VALUE, MISSING);
    }

    @Override
    public void addOrder(long orderId, boolean isBid, long price, long qty) {
        addOrderReturningHandle(orderId, isBid, price, qty);
    }

    @Override
    public long addOrderReturningHandle(long orderId, boolean isBid, long price, long qty) {
        int idx = cfg.priceToIndex(price);
        int slot = allocateSlot();
        setL(slotOrderId, slot, orderId);
        setL(slotQty, slot, qty);
        setI(slotPriceIdx, slot, idx);
        setFlag(slotIsBid, slot, isBid);
        setFlag(slotLive, slot, true);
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
        setFlag(slotLive, slot, false);
        freeSlots.push(slot);
        return true;
    }

    @Override
    public boolean cancelByHandle(long handle) {
        if (!isLiveHandle(handle)) {
            return false;
        }
        int slot = (int) handle;
        orderIndex.remove(getL(slotOrderId, slot));
        detachSlot(slot);
        setFlag(slotLive, slot, false);
        freeSlots.push(slot);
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
        return bestBidIdx == -1 ? 0 : getL(bidQty, bestBidIdx);
    }

    @Override
    public long bestAskQty() {
        return bestAskIdx == -1 ? 0 : getL(askQty, bestAskIdx);
    }

    @Override
    public long qtyAtPrice(boolean isBid, long price) {
        int idx = cfg.priceToIndex(price);
        if (idx < 0 || idx >= levels) { return 0; }
        return getL(isBid ? bidQty : askQty, idx);
    }

    @Override
    public int topLevels(boolean isBid, int maxLevels, long[] outPrices, long[] outQtys) {
        TwoLevelBitSet bits = isBid ? bidBits : askBits;
        MemorySegment qtyArr = isBid ? bidQty : askQty;
        int idx = isBid ? bestBidIdx : bestAskIdx;
        int n = 0;
        while (idx != -1 && n < maxLevels) {
            outPrices[n] = cfg.indexToPrice(idx);
            outQtys[n] = getL(qtyArr, idx);
            n++;
            idx = isBid ? bits.highestSetAtOrBelow(idx - 1) : bits.lowestSetAtOrAbove(idx + 1);
        }
        return n;
    }

    @Override
    public boolean reduceQty(long orderId, long qty) {
        int slot = orderIndex.get(orderId);
        return slot != MISSING && reduceQtyInternal(slot, qty);
    }

    @Override
    public boolean reduceQtyByHandle(long handle, long qty) {
        if (!isLiveHandle(handle)) {
            return false;
        }
        return reduceQtyInternal((int) handle, qty);
    }

    private boolean reduceQtyInternal(int slot, long qty) {
        long curQty = getL(slotQty, slot);
        long dec = Math.min(qty, curQty);
        long remaining = curQty - dec;
        setL(slotQty, slot, remaining);
        int idx = getI(slotPriceIdx, slot);
        boolean isBid = getFlag(slotIsBid, slot);
        MemorySegment qtyArr = isBid ? bidQty : askQty;
        setL(qtyArr, idx, getL(qtyArr, idx) - dec);
        if (remaining <= 0) {
            orderIndex.remove(getL(slotOrderId, slot));
            detachSlot(slot);
            setFlag(slotLive, slot, false);
            freeSlots.push(slot);
        }
        return true;
    }

    private boolean increaseQtyInternal(int slot, long qty) {
        setL(slotQty, slot, getL(slotQty, slot) + qty);
        int idx = getI(slotPriceIdx, slot);
        boolean isBid = getFlag(slotIsBid, slot);
        MemorySegment qtyArr = isBid ? bidQty : askQty;
        setL(qtyArr, idx, getL(qtyArr, idx) + qty);
        return true;
    }

    @Override
    public boolean increaseQuantity(long orderId, long qty) {
        int slot = orderIndex.get(orderId);
        return slot != MISSING && increaseQtyInternal(slot, qty);
    }

    @Override
    public boolean increaseQuantityByHandle(long handle, long qty) {
        if (!isLiveHandle(handle)) {
            return false;
        }
        return increaseQtyInternal((int) handle, qty);
    }

    private void relocate(int slot, long newPrice, long newQty) {
        detachSlot(slot);
        int newIdx = cfg.priceToIndex(newPrice);
        setI(slotPriceIdx, slot, newIdx);
        setL(slotQty, slot, newQty);
        linkIntoLevel(getFlag(slotIsBid, slot), newIdx, slot);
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
        for (int i = 0; i < levels; i++) {
            setI(bidLevelHead, i, -1);
            setI(askLevelHead, i, -1);
            setL(bidQty, i, 0);
            setL(askQty, i, 0);
        }
        bidBits.clearAll();
        askBits.clearAll();
        for (int i = 0; i < nextFreeSlot; i++) {
            setFlag(slotLive, i, false);
        }
        orderIndex.clear();
        freeSlots.clear();
        nextFreeSlot = 0;
        bestBidIdx = -1;
        bestAskIdx = -1;
    }

    /**
     * Releases the off-heap memory backing this book. The book is unusable afterwards.
     */
    @Override
    public void close() {
        arena.close();
    }

    private MemorySegment allocInt(int count, int fillValue) {
        MemorySegment seg = arena.allocate(ValueLayout.JAVA_INT, Math.max(1, count));
        for (int i = 0; i < count; i++) { seg.setAtIndex(ValueLayout.JAVA_INT, i, fillValue); }
        return seg;
    }

    private MemorySegment allocLong(int count, long fillValue) {
        MemorySegment seg = arena.allocate(ValueLayout.JAVA_LONG, Math.max(1, count));
        for (int i = 0; i < count; i++) { seg.setAtIndex(ValueLayout.JAVA_LONG, i, fillValue); }
        return seg;
    }

    private static int getI(MemorySegment s, int idx) {
        return s.getAtIndex(ValueLayout.JAVA_INT, idx);
    }

    private static void setI(MemorySegment s, int idx, int v) {
        s.setAtIndex(ValueLayout.JAVA_INT, idx, v);
    }

    private static long getL(MemorySegment s, int idx) {
        return s.getAtIndex(ValueLayout.JAVA_LONG, idx);
    }

    private static void setL(MemorySegment s, int idx, long v) {
        s.setAtIndex(ValueLayout.JAVA_LONG, idx, v);
    }

    private static boolean getFlag(MemorySegment s, int idx) {
        return s.get(ValueLayout.JAVA_BYTE, idx) != 0;
    }

    private static void setFlag(MemorySegment s, int idx, boolean v) {
        s.set(ValueLayout.JAVA_BYTE, idx, (byte) (v ? 1 : 0));
    }

    private int allocateSlot() {
        return freeSlots.size() == 0 ? nextFreeSlot++ : freeSlots.pop();
    }

    private void linkIntoLevel(boolean isBid, int idx, int slot) {
        MemorySegment levelHead = isBid ? bidLevelHead : askLevelHead;
        MemorySegment qtyArr = isBid ? bidQty : askQty;
        TwoLevelBitSet bits = isBid ? bidBits : askBits;

        int oldHead = getI(levelHead, idx);
        boolean wasEmpty = oldHead == -1;
        setI(slotNext, slot, oldHead);
        setI(slotPrev, slot, -1);
        if (oldHead != -1) { setI(slotPrev, oldHead, slot); }
        setI(levelHead, idx, slot);
        setL(qtyArr, idx, getL(qtyArr, idx) + getL(slotQty, slot));
        if (wasEmpty) { bits.set(idx); }

        if (isBid) {
            if (bestBidIdx == -1 || idx > bestBidIdx) { bestBidIdx = idx; }
        } else {
            if (bestAskIdx == -1 || idx < bestAskIdx) { bestAskIdx = idx; }
        }
    }

    private void detachSlot(int slot) {
        int idx = getI(slotPriceIdx, slot);
        boolean isBid = getFlag(slotIsBid, slot);
        MemorySegment levelHead = isBid ? bidLevelHead : askLevelHead;
        MemorySegment qtyArr = isBid ? bidQty : askQty;
        TwoLevelBitSet bits = isBid ? bidBits : askBits;

        int prev = getI(slotPrev, slot);
        int next = getI(slotNext, slot);
        if (prev != -1) { setI(slotNext, prev, next); } else { setI(levelHead, idx, next); }
        if (next != -1) { setI(slotPrev, next, prev); }
        setL(qtyArr, idx, getL(qtyArr, idx) - getL(slotQty, slot));

        if (getI(levelHead, idx) == -1) {
            bits.clear(idx);
            if (isBid && idx == bestBidIdx) {
                bestBidIdx = bidBits.highestSetAtOrBelow(idx - 1);
            } else if (!isBid && idx == bestAskIdx) {
                bestAskIdx = askBits.lowestSetAtOrAbove(idx + 1);
            }
        }
    }

    private boolean isLiveHandle(long handle) {
        int slot = (int) handle;
        return slot >= 0 && slot < nextFreeSlot && getFlag(slotLive, slot);
    }


}