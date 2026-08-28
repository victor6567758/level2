package orderbook;

import orderbook.v1.TreeMapHashMapOrderBook;
import orderbook.v2.TreeMapIntrusiveOrderBook;
import orderbook.v3.PriceArrayIntrusiveOrderBook;
import orderbook.v4.PriceArrayBitmapOrderBook;
import orderbook.v5.BitmapPrimitiveArrayOrderBook;
import orderbook.v6.PooledArrayOrderBook;
import orderbook.v7.OffHeapOrderBook;
import org.junit.jupiter.api.Test;
import org.openjdk.jmh.annotations.*;
import org.openjdk.jmh.infra.Blackhole;
import org.openjdk.jmh.results.RunResult;
import org.openjdk.jmh.runner.Runner;
import org.openjdk.jmh.runner.options.Options;
import org.openjdk.jmh.runner.options.OptionsBuilder;
import org.openjdk.jmh.runner.options.TimeValue;

import java.util.*;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Function;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

public class OrderBookBenchmarkTest {

    private static final Map<String, Function<OrderBookConfig, L2OrderBook>> BOOK_FACTORIES;

    static {
        Map<String, Function<OrderBookConfig, L2OrderBook>> m = new LinkedHashMap<>();
        m.put("V1", cfg -> new TreeMapHashMapOrderBook(cfg.maxOrders));
        m.put("V2", cfg -> new TreeMapIntrusiveOrderBook(cfg.maxOrders));
        m.put("V3", PriceArrayIntrusiveOrderBook::new);
        m.put("V4", PriceArrayBitmapOrderBook::new);
        m.put("V5", BitmapPrimitiveArrayOrderBook::new);
        m.put("V6", PooledArrayOrderBook::new);
        m.put("V7", OffHeapOrderBook::new);
        BOOK_FACTORIES = Collections.unmodifiableMap(m);
    }

    /** Ordered list of registered impl names, e.g. ["V1", "V2", ..., "V7"]. Drives the report layout. */
    private static final List<String> IMPL_NAMES = List.copyOf(BOOK_FACTORIES.keySet());

    private static L2OrderBook createBook(String impl, OrderBookConfig cfg) {
        Function<OrderBookConfig, L2OrderBook> factory = BOOK_FACTORIES.get(impl);
        if (factory == null) {
            throw new IllegalArgumentException(
                    "Unknown impl '" + impl + "'; registered: " + IMPL_NAMES);
        }
        return factory.apply(cfg);
    }

    private Collection<RunResult> runBenchmarks() throws Exception {
        Options options = new OptionsBuilder()
                .include(this.getClass().getName() + ".*")
                .param("impl", IMPL_NAMES.toArray(new String[0]))
                .mode(Mode.Throughput)
                .warmupTime(TimeValue.milliseconds(1000))
                .warmupIterations(1)
                .measurementTime(TimeValue.milliseconds(1000))
                .measurementIterations(1)
                .forks(1)
                .shouldFailOnError(true)
                .shouldDoGC(true)
                //.addProfiler(StackProfiler.class, "lines=20;top=5;detailLine=true;")
                .build();

        return new Runner(options).run();
    }

    @Test
    void testBenchmarks() throws Exception {
        Collection<RunResult> benchmarkResults = runBenchmarks();
        assertFalse(benchmarkResults.isEmpty());
        printComparisonReport(benchmarkResults);
    }

    @State(Scope.Thread)
    public static class BenchmarkState {

        @Param({})
        private String impl;

        private static final long MIN_PRICE = 90_000;
        private static final long MAX_PRICE = 110_000;
        private static final int MAX_ORDERS = 200_000;
        private static final int PRESEED_ORDERS = 50000;

        private L2OrderBook book;
        private Random rnd;
        private long nextOrderId;
        private long[] liveIds;
        private long[] liveHandles;
        private int liveCount;

        private final long[] depthPrices = new long[10];
        private final long[] depthQtys = new long[10];

        @Setup(Level.Trial)
        public void setup() {
            OrderBookConfig cfg = new OrderBookConfig(MIN_PRICE, MAX_PRICE, MAX_ORDERS);
            book = createBook(impl, cfg);

            rnd = ThreadLocalRandom.current();
            nextOrderId = 1;
            liveIds = new long[MAX_ORDERS];
            liveHandles = new long[MAX_ORDERS];
            liveCount = 0;

            for (int i = 0; i < PRESEED_ORDERS; i++) {
                addRandomOrder();
            }
        }

        @TearDown(Level.Trial)
        public void tearDown() {
            // Generic close instead of a special-cased offHeapBook field: any current or
            // future implementation that owns off-heap/native resources just needs to
            // implement AutoCloseable and gets cleaned up automatically.
            if (book instanceof AutoCloseable closeable) {
                try {
                    closeable.close();
                } catch (Exception e) {
                    throw new RuntimeException("Failed to close book impl " + impl, e);
                }
            }
        }

        private long randomPrice() {
            return MIN_PRICE + rnd.nextInt((int) (MAX_PRICE - MIN_PRICE + 1));
        }

        private void addRandomOrder() {
            long id = nextOrderId++;
            boolean isBid = rnd.nextBoolean();
            long price = randomPrice();
            long qty = 1 + rnd.nextInt(1000);
            long handle = book.addOrderReturningHandle(id, isBid, price, qty);
            if (liveCount < liveIds.length) {
                liveIds[liveCount] = id;
                liveHandles[liveCount] = handle;
                liveCount++;
            }
        }

        private long takeRandomLiveId() {
            int idx = rnd.nextInt(liveCount);
            long id = liveIds[idx];
            int last = --liveCount;
            liveIds[idx] = liveIds[last];
            liveHandles[idx] = liveHandles[last];
            return id;
        }
    }

    /**
     * Steady-state churn: cancel a random resting order, add a fresh one. Book size stays ~constant.
     */
    @Benchmark
    public void addCancelChurn(BenchmarkState state, Blackhole bh) {
        long cancelId = state.takeRandomLiveId();
        bh.consume(state.book.cancelOrder(cancelId));
        state.addRandomOrder();
    }

    /**
     * Pure add throughput; occasionally cancels to keep the book from growing beyond capacity.
     */
    @Benchmark
    public void addOnly(BenchmarkState state, Blackhole bh) {
        if (state.liveCount >= state.liveIds.length - 1) {
            bh.consume(state.book.cancelOrder(state.takeRandomLiveId()));
        }
        state.addRandomOrder();
        bh.consume(state.liveCount);
    }

    /**
     * Pure cancel throughput (re-adds afterwards so the benchmark can run indefinitely).
     */
    @Benchmark
    public void cancelOnly(BenchmarkState state, Blackhole bh) {
        if (state.liveCount == 0) {
            state.addRandomOrder();
        }
        long id = state.takeRandomLiveId();
        bh.consume(state.book.cancelOrder(id));
        state.addRandomOrder(); // keep book size stable for the next iteration
    }

    /**
     * Top-of-book read throughput: best bid/ask price + qty, no mutation.
     */
    @Benchmark
    public void topOfBookRead(BenchmarkState state, Blackhole bh) {
        bh.consume(state.book.bestBidPrice());
        bh.consume(state.book.bestBidQty());
        bh.consume(state.book.bestAskPrice());
        bh.consume(state.book.bestAskQty());
    }

    /**
     * 10-level depth snapshot read throughput, alternating sides.
     */
    @Benchmark
    public void topLevelsRead(BenchmarkState state, Blackhole bh) {
        bh.consume(state.book.topLevels(true, 10, state.depthPrices, state.depthQtys));
        bh.consume(state.book.topLevels(false, 10, state.depthPrices, state.depthQtys));
    }

    /**
     * Partial-fill throughput, orderId-addressed. The same id is always tracked afterwards for
     * simplicity - if the reduction fully consumed it, subsequent operations against that id are
     * harmless no-ops (both reduceQty/cancelOrder return false for a dead id), which slowly
     * lowers the live population over a very long run but keeps the benchmark body
     * allocation-free and branch-simple.
     */
    @Benchmark
    public void reduceQtyChurn(BenchmarkState state, Blackhole bh) {
        int idx = state.rnd.nextInt(state.liveCount);
        long id = state.liveIds[idx];
        long qty = 1 + state.rnd.nextInt(600);
        bh.consume(state.book.reduceQty(id, qty));
    }

    /**
     * Partial-fill throughput, handle-addressed. Compare against reduceQtyChurn to see
     * the effect of skipping the orderId hash lookup.
     */
    @Benchmark
    public void reduceQtyByHandleChurn(BenchmarkState state, Blackhole bh) {
        int idx = state.rnd.nextInt(state.liveCount);
        long handle = state.liveHandles[idx];
        long qty = 1 + state.rnd.nextInt(600);
        bh.consume(state.book.reduceQtyByHandle(handle, qty));
    }

    /**
     * Cancel/replace throughput, orderId-addressed: modify a random resting order's price and qty in place.
     */
    @Benchmark
    public void modifyOrderChurn(BenchmarkState state, Blackhole bh) {
        int idx = state.rnd.nextInt(state.liveCount);
        long id = state.liveIds[idx];
        bh.consume(state.book.modifyOrder(id, state.randomPrice(), 1 + state.rnd.nextInt(1000)));
    }

    /**
     * Cancel/replace throughput, handle-addressed. Compare against modifyOrderChurn to
     * see the effect of skipping the orderId hash lookup - the handle stays valid across the
     * relocation, so this can be called repeatedly on the same cached handle.
     */
    @Benchmark
    public void modifyByHandleChurn(BenchmarkState state, Blackhole bh) {
        int idx = state.rnd.nextInt(state.liveCount);
        long handle = state.liveHandles[idx];
        bh.consume(state.book.modifyByHandle(handle, state.randomPrice(), 1 + state.rnd.nextInt(1000)));
    }

    private void printComparisonReport(Collection<RunResult> results) {

        List<RunResult> benchmarkResults = results.stream()
                .filter(r -> !r.getPrimaryResult().getLabel().endsWith(":stack"))
                .toList();

        Map<String, Map<String, RunResult>> byBenchmark =
                benchmarkResults.stream()
                        .collect(Collectors.groupingBy(
                                r -> r.getPrimaryResult().getLabel()
                                        .substring(r.getPrimaryResult().getLabel().lastIndexOf('.') + 1),
                                LinkedHashMap::new,
                                Collectors.toMap(
                                        r -> r.getParams().getParam("impl"),
                                        r -> r,
                                        (a, b) -> a
                                )
                        ));

        int nameWidth = 24;
        int colWidth = 9;
        int totalWidth = nameWidth + colWidth * IMPL_NAMES.size();

        System.out.println();
        System.out.println("=".repeat(totalWidth));

        StringBuilder header = new StringBuilder(String.format("%-" + nameWidth + "s", "Benchmark"));
        for (String name : IMPL_NAMES) {
            header.append(String.format("%" + colWidth + "s", name));
        }
        System.out.println(header);
        System.out.println("-".repeat(totalWidth));

        byBenchmark.entrySet().stream()
                .sorted(Map.Entry.comparingByKey())
                .forEach(entry -> {

                    System.out.printf("%-" + nameWidth + "s", entry.getKey());

                    for (String name : IMPL_NAMES) {
                        RunResult result = entry.getValue().get(name);

                        if (result == null) {
                            System.out.printf("%" + colWidth + "s", "-");
                        } else {
                            System.out.printf(
                                    "%" + colWidth + "s",
                                    formatScore(result.getPrimaryResult().getScore())
                            );
                        }
                    }

                    System.out.println();
                });

        System.out.println("=".repeat(totalWidth));
        System.out.println();
    }


    private String formatScore(double score) {
        if (score >= 1_000_000_000) {
            return String.format("%.2fB", score / 1_000_000_000);
        }

        if (score >= 1_000_000) {
            return String.format("%.2fM", score / 1_000_000);
        }

        if (score >= 1_000) {
            return String.format("%.2fK", score / 1_000);
        }

        return String.format("%.2f", score);
    }

}
