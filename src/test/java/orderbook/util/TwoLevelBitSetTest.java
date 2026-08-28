package orderbook.util;

import org.junit.jupiter.api.Test;

import java.util.Random;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.*;


class TwoLevelBitSetTest {

    @Test
    void emptySetReturnsMinusOneEverywhere() {
        TwoLevelBitSet b = new TwoLevelBitSet(200);
        assertEquals(-1, b.highestSetAtOrBelow(0));
        assertEquals(-1, b.highestSetAtOrBelow(100));
        assertEquals(-1, b.highestSetAtOrBelow(199));
        assertEquals(-1, b.highestSetAtOrBelow(-1));
        assertEquals(-1, b.lowestSetAtOrAbove(0));
        assertEquals(-1, b.lowestSetAtOrAbove(100));
        assertEquals(-1, b.lowestSetAtOrAbove(199));
        // from >= size is out of range -> -1
        assertEquals(-1, b.lowestSetAtOrAbove(200));
    }

    @Test
    void singleBitFoundFromAllQueryPositions() {
        TwoLevelBitSet b = new TwoLevelBitSet(200);
        b.set(100);

        // lowestSetAtOrAbove scans upward
        assertEquals(100, b.lowestSetAtOrAbove(0));
        assertEquals(100, b.lowestSetAtOrAbove(99));
        assertEquals(100, b.lowestSetAtOrAbove(100));
        assertEquals(-1, b.lowestSetAtOrAbove(101));
        assertEquals(-1, b.lowestSetAtOrAbove(199));

        // highestSetAtOrBelow scans downward
        assertEquals(-1, b.highestSetAtOrBelow(99));
        assertEquals(100, b.highestSetAtOrBelow(100));
        assertEquals(100, b.highestSetAtOrBelow(101));
        assertEquals(100, b.highestSetAtOrBelow(199));
    }

    @Test
    void exactBitAtIndex63AndAcrossWordBoundary() {
        // 63 is the last bit of base word 0; 64 the first bit of word 1.
        TwoLevelBitSet b = new TwoLevelBitSet(200);
        b.set(63);
        b.set(64);

        assertEquals(63, b.highestSetAtOrBelow(63));
        assertEquals(64, b.highestSetAtOrBelow(64));
        assertEquals(64, b.highestSetAtOrBelow(65));
        assertEquals(-1, b.highestSetAtOrBelow(62)); // nothing set below 63
        assertEquals(63, b.lowestSetAtOrAbove(63)); // 63 itself is set
        assertEquals(64, b.lowestSetAtOrAbove(64));
        assertEquals(-1, b.lowestSetAtOrAbove(65));

        b.clear(64);
        assertEquals(63, b.highestSetAtOrBelow(64)); // falls back into previous word
        assertEquals(-1, b.lowestSetAtOrAbove(64));
    }

    @Test
    void skipsManyEmptyWordsViaSummaryLayer() {
        // Set bits only in far-apart words; queries must skip over the gap
        // using the summary bitmap, not return a stale/zero result.
        TwoLevelBitSet b = new TwoLevelBitSet(5_000);
        b.set(5);            // base word 0
        b.set(1_000);        // base word 15
        b.set(4_999);        // base word 78

        assertEquals(1_000, b.lowestSetAtOrAbove(6));
        assertEquals(1_000, b.highestSetAtOrBelow(4_998));
        assertEquals(4_999, b.lowestSetAtOrAbove(1_001));
        assertEquals(4_999, b.highestSetAtOrBelow(4_999));
        assertEquals(5, b.highestSetAtOrBelow(999));
        assertEquals(5, b.lowestSetAtOrAbove(0));

        // Clearing the top bit must re-skip the whole gap downward.
        b.clear(4_999);
        assertEquals(1_000, b.highestSetAtOrBelow(4_999));
        assertEquals(-1, b.lowestSetAtOrAbove(1_001));

        // Clearing the middle leaves the two extremes to find each other.
        b.clear(1_000);
        assertEquals(5, b.highestSetAtOrBelow(4_999));
    }

    @Test
    void crossesSummaryWordBoundary() {
        // A size > 64*64 = 4096 bits forces more than one *summary* word,
        // exercising the linear fallback scans in the summary layer.
        TwoLevelBitSet b = new TwoLevelBitSet(10_000);
        b.set(100);          // early, summary word 0 territory
        b.set(9_000);        // base word ~140, summary word 2

        assertEquals(9_000, b.lowestSetAtOrAbove(101));
        assertEquals(100, b.highestSetAtOrBelow(8_999));
        assertEquals(9_000, b.highestSetAtOrBelow(9_999));
        assertEquals(-1, b.lowestSetAtOrAbove(9_001));

        b.clear(9_000);
        assertEquals(100, b.highestSetAtOrBelow(9_999));
    }

    @Test
    void highestAndLowestBitInSameWord() {
        TwoLevelBitSet b = new TwoLevelBitSet(200);
        b.set(70);
        b.set(75);
        b.set(80); // all in base word 1

        assertEquals(70, b.lowestSetAtOrAbove(64));
        assertEquals(75, b.lowestSetAtOrAbove(71));
        assertEquals(80, b.lowestSetAtOrAbove(76));
        assertEquals(80, b.highestSetAtOrBelow(80));
        assertEquals(75, b.highestSetAtOrBelow(79));
        assertEquals(70, b.highestSetAtOrBelow(74));
        assertEquals(-1, b.highestSetAtOrBelow(69));
    }

    @Test
    void clearRemovesBitAndSummaryTracking() {
        TwoLevelBitSet b = new TwoLevelBitSet(200);
        b.set(10);
        b.set(130);
        b.clear(10);

        // Word 0 is now empty; scans must skip straight to word 2's bit.
        assertEquals(130, b.lowestSetAtOrAbove(0));
        assertEquals(130, b.highestSetAtOrBelow(199));
        assertEquals(-1, b.highestSetAtOrBelow(129));
    }

    @Test
    void clearAllResetsEverythingAndSetIsReusable() {
        TwoLevelBitSet b = new TwoLevelBitSet(300);
        for (int i = 0; i < 300; i += 5) {
            b.set(i);
        }
        b.clearAll();
        assertEquals(-1, b.highestSetAtOrBelow(299));
        assertEquals(-1, b.lowestSetAtOrAbove(0));

        // Fully usable afterwards (this is the order-book reset path).
        b.set(42);
        assertEquals(42, b.lowestSetAtOrAbove(0));
        assertEquals(42, b.highestSetAtOrBelow(299));
    }

    @Test
    void randomizedDifferentialAgainstTreeSet() {
        // a TreeSet<Integer> of set indices; queries answered by
        // floor()/ceiling() must agree with the bitmap on every step.
        int size = 5_000;
        TwoLevelBitSet b = new TwoLevelBitSet(size);
        TreeSet<Integer> ref = new TreeSet<>();
        Random rnd = new Random(777L);

        for (int op = 0; op < 50_000; op++) {
            int idx = rnd.nextInt(size);
            switch (rnd.nextInt(3)) {
                case 0 -> {
                    b.set(idx);
                    ref.add(idx);
                }
                case 1 -> {
                    b.clear(idx);
                    ref.remove(idx);
                }
                default -> { /* query only */ }
            }

            int from = rnd.nextInt(size) - 1; // includes -1 edge case
            Integer floor = from < 0 ? null : ref.floor(from);
            assertEquals(floor == null ? -1 : floor, b.highestSetAtOrBelow(from),
                    "highestSetAtOrBelow(" + from + ") after op " + op);

            int from2 = rnd.nextInt(size + 2) - 1; // includes -1 and size edge cases
            Integer ceil = from2 < 0 ? ref.ceiling(0) : (from2 >= size ? null : ref.ceiling(from2));
            assertEquals(ceil == null ? -1 : ceil, b.lowestSetAtOrAbove(from2),
                    "lowestSetAtOrAbove(" + from2 + ") after op " + op);
        }
    }
}
