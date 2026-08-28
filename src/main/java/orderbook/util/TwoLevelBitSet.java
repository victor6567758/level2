package orderbook.util;

import java.util.Arrays;

/**
 * Two-level hierarchical bitset. A plain long[] bitmap answers
 * "next/previous set bit" queries in O(words scanned), which is fine for a
 * dense book but degrades on a sparse book spread over a wide price range -
 * you can end up stepping through many all-zero 64-bit words one at a time.
 * <p>
 * This adds a second, much smaller "summary" bitmap: one bit per *base
 * word*, set whenever that base word has any bit set at all. Finding the
 * next occupied base word becomes a scan over the summary bitmap instead of
 * the base bitmap - 64x fewer words to step through in the worst case.
 * (A third level over the summary bitmap would repeat the trick for another
 * 64x, forming a van-Emde-Boas-style tree; two levels is the sweet spot for
 * the price ranges an order book realistically uses - a few hundred thousand
 * levels means only a few thousand summary bits, i.e. a few dozen summary
 * words - so a third level buys negligible further improvement here.)
 */
public final class TwoLevelBitSet {

    private final int size;         // number of usable bits at the base level
    private final long[] base;      // base[i>>6], bit (i&63)
    private final long[] summary;   // summary[w>>6], bit (w&63) sez "base[w] != 0"

    public TwoLevelBitSet(int size) {
        this.size = size;
        int baseWords = wordsFor(size);
        this.base = new long[Math.max(1, baseWords)];
        this.summary = new long[Math.max(1, wordsFor(baseWords))];
    }

    public void set(int idx) {
        int word = idx >>> 6;
        long before = base[word];
        base[word] = before | (1L << (idx & 63));
        if (before == 0) {
            summary[word >>> 6] |= (1L << (word & 63));
        }
    }

    public void clear(int idx) {
        int word = idx >>> 6;
        base[word] &= ~(1L << (idx & 63));
        if (base[word] == 0) {
            summary[word >>> 6] &= ~(1L << (word & 63));
        }
    }

    /**
     * Highest set bit at index from, or -1 if none.
     */
    public int highestSetAtOrBelow(int from) {
        if (from < 0) {
            return -1;
        }
        int word = from >>> 6;
        long masked = base[word] & maskAtOrBelow(from & 63);
        if (masked != 0) {
            return (word << 6) + highestBit(masked);
        }
        int prevWord = summaryHighestAtOrBelow(word - 1);
        if (prevWord == -1) { return -1; }
        return (prevWord << 6) + highestBit(base[prevWord]);
    }

    /**
     * Lowest set bit at index from, or -1 if none.
     */
    public int lowestSetAtOrAbove(int from) {
        if (from < 0) {
            from = 0; // clamp negative: any set bit is at-or-above a negative index (mirrors highestSetAtOrBelow guard)
        }
        if (from >= size) {
            return -1;
        }
        int word = from >>> 6;
        long masked = base[word] & maskAtOrAbove(from & 63);
        if (masked != 0) {
            return (word << 6) + lowestBit(masked);
        }
        int nextWord = summaryLowestAtOrAbove(word + 1);
        if (nextWord == -1) {
            return -1;
        }
        return (nextWord << 6) + lowestBit(base[nextWord]);
    }


    public void clearAll() {
        Arrays.fill(base, 0);
        Arrays.fill(summary, 0);
    }

    /**
     * Builds a mask with bits 0..bit set (inclusive), all higher bits zero.
     * Used to keep only the portion of a word that is "at or below" a position.
     * <p>
     * Example: maskAtOrBelow(3)
     * bit + 1 = 4  ->  1L << 4        = ...00010000
     * minus 1        = ...00001111   (bits 0-3 set)
     * <p>
     * Example: maskAtOrBelow(0)
     * 1L << 1 = ...00000010, minus 1 = ...00000001    (only bit 0 set)
     * <p>
     * Special case maskAtOrBelow(63): can't compute via 1L << 64 (Java shifts
     * wrap mod 64, so 1L << 64 == 1L << 0 == 1, giving the wrong answer 0).
     * Bit 63 at-or-below means "everything", so we return -1L directly
     * (all 64 bits set: ...11111111).
     */
    private static long maskAtOrBelow(int bit) {
        return bit == 63 ? -1L : ((1L << (bit + 1)) - 1);
    }

    /**
     * Builds a mask with bits bit..63 set (inclusive), all lower bits zero.
     * Used to keep only the portion of a word that is "at or above" a position.
     * <p>
     * Example: maskAtOrAbove(3)
     * ~0L       = ...11111111  (all bits set)
     * ~0L << 3  = ...11111000  (bits 0-2 cleared, bits 3-63 set)
     * <p>
     * Example: maskAtOrAbove(0)
     * ~0L << 0 = ...11111111   (everything is at-or-above bit 0)
     * <p>
     * No special case needed at bit=63 (~0L << 63 = 1000...0, correctly
     * leaving only bit 63 set) since the shift amount here never reaches 64.
     */
    private static long maskAtOrAbove(int bit) {
        return ~0L << bit;
    }

    /**
     * Returns the index (0-63) of the highest (most significant) set bit.
     * Precondition: word != 0 (callers only invoke this on known non-zero words).
     * <p>
     * Example: word = ...00010000 (bit 4 set)
     * numberOfLeadingZeros(word) = 59   (59 zero bits above bit 4)
     * 63 - 59 = 4  ->  highest set bit is at index 4
     * <p>
     * Example: word = ...00010100 (bits 2 and 4 set)
     * numberOfLeadingZeros = 59  ->  63 - 59 = 4  (returns the higher one)
     */
    private static int highestBit(long word) {
        return 63 - Long.numberOfLeadingZeros(word);
    }

    /**
     * Returns the index (0-63) of the lowest (least significant) set bit.
     * Precondition: word != 0 (callers only invoke this on known non-zero words).
     * <p>
     * Example: word = ...00010100 (bits 2 and 4 set)
     * numberOfTrailingZeros(word) = 2  ->  lowest set bit is at index 2
     * <p>
     * Example: word = ...00000001 (bit 0 set)
     * numberOfTrailingZeros(word) = 0  ->  lowest set bit is at index 0
     */
    private static int lowestBit(long word) {
        return Long.numberOfTrailingZeros(word);
    }


    private static int wordsFor(int bits) {
        return (bits + 63) >>> 6;
    }

    /**
     * Highest base-word index with any bit set, at or below `from`, using the summary layer.
     */
    private int summaryHighestAtOrBelow(int from) {
        if (from < 0) {
            return -1;
        }
        int word = from >>> 6;
        long masked = summary[word] & maskAtOrBelow(from & 63);
        if (masked != 0) {
            return (word << 6) + highestBit(masked);
        }
        for (int w = word - 1; w >= 0; w--) {
            if (summary[w] != 0) {
                return (w << 6) + highestBit(summary[w]);
            }
        }
        return -1;
    }


    /**
     * Lowest base-word index with any bit set, at or above `from`, using the summary layer.
     */
    private int summaryLowestAtOrAbove(int from) {
        if (from >= base.length) {
            return -1;
        }
        int word = from >>> 6;
        long masked = summary[word] & maskAtOrAbove(from & 63);
        if (masked != 0) {
            return (word << 6) + lowestBit(masked);
        }
        for (int w = word + 1; w < summary.length; w++) {
            if (summary[w] != 0) {
                return (w << 6) + lowestBit(summary[w]);
            }
        }
        return -1;
    }


}
