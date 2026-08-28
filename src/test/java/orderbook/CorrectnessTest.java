package orderbook;

import orderbook.v1.TreeMapHashMapOrderBook;
import orderbook.v2.TreeMapIntrusiveOrderBook;
import orderbook.v3.PriceArrayIntrusiveOrderBook;
import orderbook.v4.PriceArrayBitmapOrderBook;
import orderbook.v5.BitmapPrimitiveArrayOrderBook;
import orderbook.v6.PooledArrayOrderBook;
import orderbook.v7.OffHeapOrderBook;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.DisplayName;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import java.util.concurrent.ThreadLocalRandom;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;


class CorrectnessTest {

    private static final long MIN_PRICE = 9_000;
    private static final long MAX_PRICE = 11_000;
    private static final int MAX_ORDERS = 20_000;

    private ReferenceModel ref;
    private List<NamedBook> books;
    private OffHeapOrderBook offHeapBook; // kept separately so it can be closed deterministically

    @BeforeEach
    void createReferenceModelAndAllImplementations() {
        OrderBookConfig cfg = new OrderBookConfig(MIN_PRICE, MAX_PRICE, MAX_ORDERS);
        ref = new ReferenceModel();
        offHeapBook = new OffHeapOrderBook(cfg);
        books = List.of(
                new NamedBook("V1 TreeMap+HashMap", new TreeMapHashMapOrderBook(MAX_ORDERS)),
                new NamedBook("V2 TreeMap+Intrusive", new TreeMapIntrusiveOrderBook(MAX_ORDERS)),
                new NamedBook("V3 PriceArray+Intrusive", new PriceArrayIntrusiveOrderBook(cfg)),
                new NamedBook("V4 PriceArray+Bitmap", new PriceArrayBitmapOrderBook(cfg)),
                new NamedBook("V5 Bitmap+PrimitiveArrays", new BitmapPrimitiveArrayOrderBook(cfg)),
                new NamedBook("V6 ObjectPool", new PooledArrayOrderBook(cfg)),
                new NamedBook("V7 OffHeap MemorySegment", offHeapBook));
    }

    @AfterEach
    void closeOffHeapResources() {
        offHeapBook.close();
    }

    @Nested
    @DisplayName("Single operation behaviour, given/when/then per op")
    class SingleOperationBehaviour {

        @Test
        @DisplayName("Given an empty book, when an order is added, then best price/qty match on every impl")
        void addOrder_updatesBestPriceAndQty() {
            // Given: every book starts empty (fixture)

            // When: a single bid is added to the reference model and every impl
            long id = 1L;
            long price = 10_000L;
            long qty = 500L;
            addToAll(id, true, price, qty);

            // Then: best bid price/qty agree with the reference model on every impl
            assertAllBooksAgreeWithReference(0);
        }

        @Test
        @DisplayName("Given a resting order, when it is cancelled by orderId, then the level empties on every impl")
        void cancelOrder_removesLevelWhenLastOrderLeaves() {
            // Given: one resting bid
            long id = 1L;
            addToAll(id, true, 10_000L, 500L);

            // When: it is cancelled by orderId
            boolean refResult = ref.cancelOrder(id);
            for (NamedBook nb : books) {
                boolean res = nb.book.cancelOrder(id);
                assertEquals(refResult, res, () -> msg(0, nb, "cancelOrder result"));
                nb.handles.remove(id);
            }

            // Then: no best bid remains anywhere
            assertAllBooksAgreeWithReference(1);
        }

        @Test
        @DisplayName("Given a resting order, when it is cancelled by handle, then the level empties on every impl")
        void cancelByHandle_removesLevelWhenLastOrderLeaves() {
            // Given: one resting ask
            long id = 1L;
            addToAll(id, false, 10_050L, 300L);

            // When: it is cancelled via its cached handle
            boolean refResult = ref.cancelOrder(id);
            for (NamedBook nb : books) {
                Long handle = nb.handles.remove(id);
                boolean res = handle != null && nb.book.cancelByHandle(handle);
                assertEquals(refResult, res, () -> msg(0, nb, "cancelByHandle result"));
            }

            // Then: no best ask remains anywhere
            assertAllBooksAgreeWithReference(1);
        }

        @Test
        @DisplayName("Given a resting order, when qty is partially reduced, then remaining qty matches on every impl")
        void reduceQty_partialFill_leavesOrderResting() {
            // Given: one resting bid with more qty than we're about to remove
            long id = 1L;
            addToAll(id, true, 10_000L, 500L);

            // When: qty is reduced by less than the full amount
            long dec = 200L;
            boolean refResult = ref.reduceQty(id, dec);
            for (NamedBook nb : books) {
                boolean res = nb.book.reduceQty(id, dec);
                assertEquals(refResult, res, () -> msg(0, nb, "reduceQty result"));
            }

            // Then: the order is still resting with reduced qty, agreeing everywhere
            assertAllBooksAgreeWithReference(1);
        }

        @Test
        @DisplayName("Given a resting order, when qty is reduced to zero via handle, then the order is fully removed")
        void reduceQtyByHandle_fullFill_removesOrder() {
            // Given: one resting ask
            long id = 1L;
            addToAll(id, false, 10_050L, 300L);

            // When: qty is reduced by at least the full resting amount, via handle
            long dec = 300L;
            boolean refResult = ref.reduceQty(id, dec);
            boolean fullyRemoved = !ref.orders.containsKey(id);
            for (NamedBook nb : books) {
                Long handle = nb.handles.get(id);
                boolean res = handle != null && nb.book.reduceQtyByHandle(handle, dec);
                assertEquals(refResult, res, () -> msg(0, nb, "reduceQtyByHandle result"));
                if (fullyRemoved) { nb.handles.remove(id); }
            }

            // Then: nothing remains resting anywhere
            assertTrue(fullyRemoved);
            assertAllBooksAgreeWithReference(1);
        }

        @Test
        @DisplayName("Given a resting order, when modified by orderId, then it relocates to the new price/qty on every impl")
        void modifyOrder_relocatesToNewPriceAndQty() {
            // Given: one resting bid at the original price
            long id = 1L;
            addToAll(id, true, 10_000L, 500L);

            // When: it is modified (cancel/replace) to a new price and qty
            long newPrice = 10_010L;
            long newQty = 250L;
            boolean refResult = ref.modifyOrder(id, newPrice, newQty);
            for (NamedBook nb : books) {
                boolean res = nb.book.modifyOrder(id, newPrice, newQty);
                assertEquals(refResult, res, () -> msg(0, nb, "modifyOrder result"));
            }

            // Then: the new price/qty is reflected everywhere, old price level is empty
            assertAllBooksAgreeWithReference(1);
            assertQtyAtPriceAgrees(10_000L, true);
            assertQtyAtPriceAgrees(newPrice, true);
        }

        @Test
        @DisplayName("Given a resting order, when modified by handle, then the handle stays valid and reflects the new state")
        void modifyByHandle_keepsHandleValidAcrossRelocation() {
            // Given: one resting ask
            long id = 1L;
            addToAll(id, false, 10_050L, 300L);

            // When: it is modified via its cached handle
            long newPrice = 10_060L;
            long newQty = 150L;
            boolean refResult = ref.modifyOrder(id, newPrice, newQty);
            for (NamedBook nb : books) {
                Long handle = nb.handles.get(id);
                boolean res = handle != null && nb.book.modifyByHandle(handle, newPrice, newQty);
                assertEquals(refResult, res, () -> msg(0, nb, "modifyByHandle result"));
            }

            // Then: the same cached handle still resolves correctly, and state matches
            for (NamedBook nb : books) {
                long got = nb.book.handleForOrderId(id);
                assertEquals(nb.handles.get(id).longValue(), got, () -> msg(0, nb, "handleForOrderId after modifyByHandle"));
            }
            assertAllBooksAgreeWithReference(1);
        }

        @Test
        @DisplayName("Given a live order, when handleForOrderId is queried, then it matches the handle cached at add time")
        void handleForOrderId_matchesCachedHandle() {
            // Given: one resting order
            long id = 1L;
            addToAll(id, true, 10_000L, 500L);

            // When / Then: resolving the handle by orderId returns exactly what was cached at add time
            for (NamedBook nb : books) {
                Long expected = nb.handles.get(id);
                long got = nb.book.handleForOrderId(id);
                assertNotNull(expected, () -> msg(0, nb, "no cached handle for id=" + id));
                assertEquals(expected.longValue(), got, () -> msg(0, nb, "handleForOrderId mismatch"));
            }
        }

        @Test
        @DisplayName("Given several resting orders across price levels, when topLevels is read, then depth snapshot matches the reference model")
        void topLevels_matchesReferenceModelDepthSnapshot() {
            // Given: several bids at different prices
            addToAll(1L, true, 10_000L, 100L);
            addToAll(2L, true, 10_005L, 200L);
            addToAll(3L, true, 10_002L, 50L);

            // When: a 3-level depth snapshot is read from each impl
            int depth = 3;
            long[][] expected = ref.topLevels(true, depth);
            long[] expPrices = expected[0], expQtys = expected[1];

            // Then: every impl's snapshot matches price-for-price, qty-for-qty, best to worst
            for (NamedBook nb : books) {
                long[] outPrices = new long[depth];
                long[] outQtys = new long[depth];
                int n = nb.book.topLevels(true, depth, outPrices, outQtys);
                assertEquals(expPrices.length, n, () -> msg(0, nb, "topLevels level count"));
                for (int j = 0; j < n; j++) {
                    final int idx = j;
                    assertEquals(expPrices[j], outPrices[j], () -> msg(0, nb, "topLevels price[" + idx + "]"));
                    assertEquals(expQtys[j], outQtys[j], () -> msg(0, nb, "topLevels qty[" + idx + "]"));
                }
            }
        }
    }

    // ==================================================================
    // Property-based / fuzz test: long random walk, same GWT shape per step.
    // ==================================================================

    @Nested
    @DisplayName("Randomized differential behaviour across a long operation sequence")
    class RandomizedDifferentialBehaviour {

        @Test
        @DisplayName("Given a random walk of add/cancel/reduce/modify ops, when applied to every impl, then all agree with the reference model at every step")
        void allImplementationsAgreeWithReferenceModelOverRandomWalk() {
            // Given: a source of randomized operations and empty books (fixture)
            int numOps = Integer.getInteger("correctness.ops", 200_000);
            Random rnd = ThreadLocalRandom.current();
            List<Long> liveIds = new ArrayList<>();
            long[] nextId = {1L};

            for (int i = 0; i < numOps; i++) {
                // When: one randomly-chosen operation is applied to the reference model and every impl
                applyRandomOperation(i, rnd, liveIds, nextId);

                // Then: core invariants (best bid/ask price+qty) hold after every single op
                assertAllBooksAgreeWithReference(i);

                // Then (periodic, cheaper to check less often): handle resolution stays consistent
                if (i % 53 == 0 && !liveIds.isEmpty()) {
                    assertHandleForOrderIdConsistent(i, rnd, liveIds);
                }

                // Then (periodic): multi-level depth snapshots agree too
                if (i % 97 == 0) {
                    assertTopLevelsAgreeAtSeveralDepths(i);
                }
            }

            // Then: a final spot-check of arbitrary price levels agrees as well
            assertArbitraryPriceLevelsAgree();

            System.out.printf("ALL OK: %d implementations agree over %d randomized operations", books.size(), numOps);
        }

        /**
         * Given the current live-order population, When: picks and applies one operation
         * (weighted by type) to both the reference model and every book implementation.
         */
        private void applyRandomOperation(int op, Random rnd, List<Long> liveIds, long[] nextId) {
            boolean nearCapacity = liveIds.size() >= MAX_ORDERS - 10;
            double r = rnd.nextDouble();

            if (liveIds.isEmpty() || (!nearCapacity && r < 0.35)) {
                whenOrderIsAdded(rnd, liveIds, nextId);
            } else if (r < 0.55) {
                whenOrderIsCancelledByOrderId(op, rnd, liveIds);
            } else if (r < 0.62) {
                whenOrderIsCancelledByHandle(op, rnd, liveIds);
            } else if (r < 0.78) {
                whenOrderQtyIsReducedByOrderId(op, rnd, liveIds);
            } else if (r < 0.90) {
                whenOrderQtyIsReducedByHandle(op, rnd, liveIds);
            } else if (r < 0.95) {
                whenOrderIsModifiedByOrderId(op, rnd, liveIds);
            } else {
                whenOrderIsModifiedByHandle(op, rnd, liveIds);
            }
        }

        private void whenOrderIsAdded(Random rnd, List<Long> liveIds, long[] nextId) {
            long id = nextId[0]++;
            boolean isBid = rnd.nextBoolean();
            long price = randomPrice(rnd);
            long qty = 1 + rnd.nextInt(1000);
            addToAll(id, isBid, price, qty);
            liveIds.add(id);
        }

        private void whenOrderIsCancelledByOrderId(int op, Random rnd, List<Long> liveIds) {
            long id = liveIds.remove(rnd.nextInt(liveIds.size()));
            boolean refResult = ref.cancelOrder(id);
            for (NamedBook nb : books) {
                boolean res = nb.book.cancelOrder(id);
                assertEquals(refResult, res, () -> msg(op, nb, "cancelOrder result"));
                nb.handles.remove(id);
            }
        }

        private void whenOrderIsCancelledByHandle(int op, Random rnd, List<Long> liveIds) {
            long id = liveIds.remove(rnd.nextInt(liveIds.size()));
            boolean refResult = ref.cancelOrder(id);
            for (NamedBook nb : books) {
                Long handle = nb.handles.remove(id);
                boolean res = handle != null && nb.book.cancelByHandle(handle);
                assertEquals(refResult, res, () -> msg(op, nb, "cancelByHandle result"));
            }
        }

        private void whenOrderQtyIsReducedByOrderId(int op, Random rnd, List<Long> liveIds) {
            int pick = rnd.nextInt(liveIds.size());
            long id = liveIds.get(pick);
            long dec = 1 + rnd.nextInt(600);
            boolean refResult = ref.reduceQty(id, dec);
            boolean fullyRemoved = !ref.orders.containsKey(id);
            for (NamedBook nb : books) {
                boolean res = nb.book.reduceQty(id, dec);
                assertEquals(refResult, res, () -> msg(op, nb, "reduceQty result"));
                if (fullyRemoved) { nb.handles.remove(id); }
            }
            if (fullyRemoved) { liveIds.remove(pick); }
        }

        private void whenOrderQtyIsReducedByHandle(int op, Random rnd, List<Long> liveIds) {
            int pick = rnd.nextInt(liveIds.size());
            long id = liveIds.get(pick);
            long dec = 1 + rnd.nextInt(600);
            boolean refResult = ref.reduceQty(id, dec);
            boolean fullyRemoved = !ref.orders.containsKey(id);
            for (NamedBook nb : books) {
                Long handle = nb.handles.get(id);
                boolean res = handle != null && nb.book.reduceQtyByHandle(handle, dec);
                assertEquals(refResult, res, () -> msg(op, nb, "reduceQtyByHandle result"));
                if (fullyRemoved) { nb.handles.remove(id); }
            }
            if (fullyRemoved) { liveIds.remove(pick); }
        }

        private void whenOrderIsModifiedByOrderId(int op, Random rnd, List<Long> liveIds) {
            long id = liveIds.get(rnd.nextInt(liveIds.size()));
            long newPrice = randomPrice(rnd);
            long newQty = 1 + rnd.nextInt(1000);
            boolean refResult = ref.modifyOrder(id, newPrice, newQty);
            for (NamedBook nb : books) {
                boolean res = nb.book.modifyOrder(id, newPrice, newQty);
                assertEquals(refResult, res, () -> msg(op, nb, "modifyOrder result"));
            }
        }

        private void whenOrderIsModifiedByHandle(int op, Random rnd, List<Long> liveIds) {
            long id = liveIds.get(rnd.nextInt(liveIds.size()));
            long newPrice = randomPrice(rnd);
            long newQty = 1 + rnd.nextInt(1000);
            boolean refResult = ref.modifyOrder(id, newPrice, newQty);
            for (NamedBook nb : books) {
                Long handle = nb.handles.get(id);
                boolean res = handle != null && nb.book.modifyByHandle(handle, newPrice, newQty);
                assertEquals(refResult, res, () -> msg(op, nb, "modifyByHandle result"));
            }
        }

        private void assertHandleForOrderIdConsistent(int op, Random rnd, List<Long> liveIds) {
            long id = liveIds.get(rnd.nextInt(liveIds.size()));
            for (NamedBook nb : books) {
                Long expected = nb.handles.get(id);
                long got = nb.book.handleForOrderId(id);
                assertNotNull(expected, () -> msg(op, nb, "handleForOrderId: no cached handle for id=" + id));
                assertEquals(expected.longValue(), got,
                        () -> msg(op, nb, "handleForOrderId id=" + id + " expected=" + expected + " got=" + got));
            }
        }

        private void assertTopLevelsAgreeAtSeveralDepths(int op) {
            for (int depth : new int[]{1, 3, 10}) {
                for (boolean side : new boolean[]{true, false}) {
                    long[][] expected = ref.topLevels(side, depth);
                    long[] expPrices = expected[0], expQtys = expected[1];
                    long[] outPrices = new long[depth], outQtys = new long[depth];
                    for (NamedBook nb : books) {
                        int n = nb.book.topLevels(side, depth, outPrices, outQtys);
                        assertEquals(expPrices.length, n,
                                () -> msg(op, nb, "topLevels level count side=" + sideName(side) + " depth=" + depth));
                        for (int j = 0; j < n; j++) {
                            final int idx = j;
                            assertEquals(expPrices[j], outPrices[j],
                                    () -> msg(op, nb, "topLevels price[" + idx + "] side=" + sideName(side) + " depth=" + depth));
                            assertEquals(expQtys[j], outQtys[j],
                                    () -> msg(op, nb, "topLevels qty[" + idx + "] side=" + sideName(side) + " depth=" + depth));
                        }
                    }
                }
            }
        }

        private void assertArbitraryPriceLevelsAgree() {
            for (long k = MIN_PRICE; k <= MAX_PRICE; k += 137) {
                final long p = k;
                long expectBid = ref.bids.getOrDefault(p, 0L);
                long expectAsk = ref.asks.getOrDefault(p, 0L);
                for (NamedBook nb : books) {
                    assertEquals(expectBid, nb.book.qtyAtPrice(true, p), () -> "qtyAtPrice book=" + nb.name + " price=" + p + " side=bid");
                    assertEquals(expectAsk, nb.book.qtyAtPrice(false, p), () -> "qtyAtPrice book=" + nb.name + " price=" + p + " side=ask");
                }
            }
        }

        private long randomPrice(Random rnd) {
            return MIN_PRICE + rnd.nextInt((int) (MAX_PRICE - MIN_PRICE + 1));
        }
    }


    /**
     * Given/When helper: adds one order to the reference model and every impl, caching the resulting handle.
     */
    private void addToAll(long id, boolean isBid, long price, long qty) {
        ref.addOrder(id, isBid, price, qty);
        for (NamedBook nb : books) {
            long handle = nb.book.addOrderReturningHandle(id, isBid, price, qty);
            nb.handles.put(id, handle);
        }
    }

    /**
     * Then helper: asserts best bid/ask price+qty agree between the reference model and every impl.
     */
    private void assertAllBooksAgreeWithReference(int op) {
        long refBidP = ref.bestBidPrice(), refAskP = ref.bestAskPrice();
        long refBidQ = ref.bestBidQty(), refAskQ = ref.bestAskQty();
        for (NamedBook nb : books) {
            L2OrderBook b = nb.book;
            assertEquals(refBidP, b.bestBidPrice(), () -> msg(op, nb, "bestBidPrice"));
            assertEquals(refBidQ, b.bestBidQty(), () -> msg(op, nb, "bestBidQty"));
            assertEquals(refAskP, b.bestAskPrice(), () -> msg(op, nb, "bestAskPrice"));
            assertEquals(refAskQ, b.bestAskQty(), () -> msg(op, nb, "bestAskQty"));
        }
    }

    /**
     * Then helper: asserts qtyAtPrice for a specific price/side agrees between the reference model and every impl.
     */
    private void assertQtyAtPriceAgrees(long price, boolean isBid) {
        long expected = (isBid ? ref.bids : ref.asks).getOrDefault(price, 0L);
        for (NamedBook nb : books) {
            assertEquals(expected, nb.book.qtyAtPrice(isBid, price),
                    () -> "qtyAtPrice book=" + nb.name + " price=" + price + " side=" + sideName(isBid));
        }
    }

    private static String sideName(boolean isBid) {
        return isBid ? "bid" : "ask";
    }

    private static String msg(int op, NamedBook nb, String what) {
        return "op=" + op + " book=" + nb.name + ": " + what;
    }


    private static final class ReferenceModel implements L2OrderBook {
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

        /**
         * Convenience snapshot form used by the assertions: returns exactly the
         * levels written by {@link #topLevels(boolean, int, long[], long[])}.
         */
        long[][] topLevels(boolean isBid, int n) {
            long[] prices = new long[n];
            long[] qtys = new long[n];
            int written = topLevels(isBid, n, prices, qtys);
            return new long[][]{Arrays.copyOf(prices, written), Arrays.copyOf(qtys, written)};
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

        /**
         * Subtract dec from the level's aggregate qty, dropping the level when it empties.
         */
        private static void removeFromLevel(TreeMap<Long, Long> side, long price, long dec) {
            side.compute(price, (p, q) -> {
                long r = (q == null ? 0 : q) - dec;
                return r <= 0 ? null : r;
            });
        }
    }

    private static final class NamedBook {
        final String name;
        final L2OrderBook book;
        final Map<Long, Long> handles = new HashMap<>();

        NamedBook(String name, L2OrderBook book) {
            this.name = name;
            this.book = book;
        }
    }
}
