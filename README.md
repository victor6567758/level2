# Level 2 Order Book from Scratch

## Introduction

The purpose of this article is to explain how we can design a Level 2 order book step by step, improving the implementation as we identify bottlenecks and trade-offs.

This is not production code. The goal is to demonstrate the design process and underlying data structures.


A Level 2 order book maintains aggregated quantity at each price level:

| BIDS Price | BIDS Qty | ASKS Price | ASKS Qty |
|----------:|---------:|----------:|---------:|
| 99.50 ← Best Bid | 150 | 100.00 ← Best Ask | 200 |
| 99.00 | 400 | 100.50 | 300 |
| 98.50 | 250 | 101.00 | 500 |

Bids are ordered from highest to lowest, while asks are ordered from lowest to highest. The difference between the best bid and best ask is the spread.

The book is typically initialized from a snapshot and then updated by market-data events:

```
Snapshot → Update → Update → Update → ...
              ↓
        Current Book State
```

Updates may add, modify, remove, or execute liquidity.

## Scope

Several production concerns are intentionally outside the scope:

- Order routing - symbols are routed to specific instances.
- Concurrency - a book is single-threaded; parallelism is achieved by using separate instances for different symbols.
- API - intentionally simplified.
- sequence validation, recovery, exchange-specific behavior, monitoring, etc.

The implementation will therefore focus on one question:

How can we build an efficient and consistent Level 2 order book, improving the design step by step?



## V1 TreeMap + HashMap
Two TreeMap<price, qty> give sorted best-price.
HashMap<orderId, Order> gives cancel/lookup. 
The baseline for everything else.
Cost: every price-level touch is O(log n), every order at a level is invisible,
only the aggregate qty is tracked, so there's no real per-order structure at a level.

## V2 Intrusive linked list per level
Each TreeMap entry becomes a PriceLevel holding a doubly-linked list of Order nodes
(FIFO time priority), plus a running totalQty.
Benefit: removing one order from a level is now O(1) - unlink via back-reference - instead of
relying on map-level bookkeeping, only level lookup itself stays O(log n).



## V3: Price Array Instead of TreeMap

Replaces V2's TreeMap<price, level> with plain arrays indexed by price - minPrice 
(via cfg.priceToIndex/indexToPrice), so level lookup for a given price becomes O(1) array indexing instead of
O(log n) tree traversal.

The details are as follows:

- Order[] head, Order[] tail - arrays of intrusive doubly-linked list ends, one slot per price index, 
holding FIFO order queues at that price.
- long[] qty - aggregate resting quantity per price index.
- bestBidIdx / bestAskIdx — cached index of the best price, maintained incrementally on insert.

New cost: sorted iteration is gone. When the best level empties out, 
finding the next-best price requires a linear scan across the array - scanDown (toward lower indices) for bids, 
scanUp (toward higher indices) for asks - walking until a non-empty slot or the array boundary is hit. 
This is the cost V4 is expected to remove with a bitmap for O(1)-ish "find nearest occupied" queries.

Other mechanics carried over from V2:

- Orders are still individually-allocated intrusive objects (prev/next pointers), not a pooled/flat structure.
- orderId -> Order lookup still goes through a boxing HashMap<Long, Order> - addressed in V5+.
- Handle support mirrors V2: a parallel Order[] handleSlots table (with a free-list stack for handle reuse) 
gives O(1) handle resolution for *ByHandle methods.
- modifyOrder/modifyByHandle relocate an order in place via relocate() - unlink from the old price slot 
(rescanning best-index if that slot emptied), then relink into the new slot 
(updating best-index if the new price improves it) - rather than doing a cancel-then-re-add.
- reduceQty/reduceQtyByHandle decrement quantity in place and fully remove the order 
(unlink + free handle + rescan best-index if needed) once qty hits zero.
- topLevels walks the array from the best index outward, skipping empty slots, to fill the requested depth — same linear-scan cost profile as the best-price-update path.


## V4: Price Array + Two-Level Occupancy Bitmap

Same price-array + intrusive-list structure as V3, but each side now also maintains a 
TwoLevelBitSet occupancy bitmap (bidBits, askBits) - one base bit per price index plus a summary bit per base word. 
This replaces V3's linear array scan for "find the next occupied price" with a hierarchical bitmap query.
It works in the way that a base bit is set whenever a price index has at least one resting order, 
cleared when it empties. A summary bit per word lets a scan skip entire empty regions instead of testing slot-by-slot.

What changes vs. V3:

- All the scattered scanUp/scanDown calls (in removeOrder, reduceQtyInternal, and relocate) are unified into a single detach()
helper: unlink from the intrusive list, decrement qty, and - if the slot is now empty - clear its bit and, 
if it was the best price, recompute bestBidIdx/bestAskIdx via 
bidBits.highestSetAtOrBelow(idx - 1) / askBits.lowestSetAtOrAbove(idx + 1).

- Insertion (addOrderReturningHandle, relocate) sets the bit on first occupancy of a slot (wasEmpty check) 
rather than relying on array-null checks during a future scan.
- topLevels walks via repeated highestSetAtOrBelow/lowestSetAtOrAbove bitmap queries instead of stepping through
raw array indices one at a time, so building a depth-N snapshot skips empty levels using the summary bits 
rather than testing each one.
- clear() additionally resets both bitmaps (clearAll()).

Benefit: finding the next occupied level after the best price empties no longer degrades toward O(range) 
in a sparse book - the summary layer lets the scan jump directly to the next non-empty base word instead 
of testing every array slot in between. 
This matters most when the book is sparse relative to a wide price range, which was V3's worst case.

Cost/complexity added: an extra bitmap data structure to maintain in lockstep with the array/list state on every 
insert, detach, and relocate - more bookkeeping per mutation in exchange for bounded-cost best-price recovery. 
orderId -> Order lookup still goes through a boxing HashMap, 
and orders remain individually-allocated intrusive objects - both still deferred to V5+.

## V5: Struct-of-Arrays, No Per-Order Objects

Orders no longer exist as individually-allocated Order nodes.
Instead, they live as rows across parallel primitive arrays ("struct of arrays"): 
slotOrderId, slotQty, slotPriceIdx, slotIsBid, plus intrusive slotNext/slotPrev - plain indices into the arrays 
rather than object references - forming each price level's doubly-linked list.

Key changes vs. V4:

- What used to be an Order instance is now just a slot index, with all its fields spread across primitive arrays.
This removes per-order allocation and pointer-chasing entirely.
- orderId -> slot lookup uses Trove's TLongIntHashMap instead of HashMap<Long, Order>, 
so cancel/lookup never boxes a Long key or touches an object on the hot path.
- Handles are essentially free. The handle returned by addOrderReturningHandle is the slot index already 
used internally, so reduceQtyByHandle/modifyByHandle/cancelByHandle go straight to array access - no hashmap 
lookup at all. The orderId hashmap is only touched when an order fully exits the book, 
or when a caller resolves a handle from an orderId via handleForOrderId.
- In-place relocation preserved: modifyOrder/modifyByHandle still relocate a slot to a new price 
level's list in place (detachSlot + linkIntoLevel) rather than cancel+re-add, 
so a price change never touches the orderId index.
- Occupancy bitmap (TwoLevelBitSet) carried over unchanged from V4 for O(1)-ish best-price recovery and 
topLevels traversal.

New cost - no slot reclamation: slot allocation is a simple bump pointer 
(nextFreeSlot++, with array doubling via growSlotArraysIfNeeded). 
Canceled slots are unlinked from their level's list (detachSlot) but the row itself is never returned to a free list - releaseSlot is an intentional no-op in V5. 
This means a long-running book with heavy churn keeps growing its backing arrays indefinitely, 
even though live order count stays flat. 
allocateSlot/releaseSlot are exposed as protected hook points specifically so V6 can override them.


## V6: Pooled Slot Allocation

The only change is how slot rows are allocated and reclaimed. V6 fills them in with a real free-list pool, backed by a TIntArrayStack:

- allocateSlot first checks the free-list; if a previously-cancelled slot is available, 
it's popped and reused. Only when the free-list is empty it falls back to super.allocateSlot() - 
V5's bump-pointer allocation (which grows the backing arrays if needed).
- releaseSlot pushes the vacated slot index onto the free-list instead of leaving it stranded, 
as V5 did.
- clear() additionally clears the free-list.

Benefit: memory use is now bounded by peak concurrent order count rather than cumulative lifetime order count - 
cancelled rows get recycled by the next addOrder.

New cost: one push/pop against the TIntArrayStack per add/cancel (or per terminal reduceQty/relocate-away), 
in exchange for capping memory growth. 



## V7: Off-Heap Storage via Arena/MemorySegment

Same layout as V6, but every large per-order-slot array is moved off-heap using Arena/MemorySegment 
(JEP 454, finalized in JDK 22) instead of being allocated as on-heap Java arrays.

What changes vs. V6:

- slotOrderId, slotQty, slotPriceIdx, slotIsBid, slotNext, slotPrev, slotLive, and the per-level arrays (bidLevelHead/askLevelHead, bidQty/askQty) all move from on-heap primitive arrays to MemorySegments allocated from a single confined Arena.
- Every array access becomes an explicit getI/setI/getL/setL/getFlag/setFlag call against a MemorySegment at a given index/offset, replacing plain array[i] indexing. slotIsBid/slotLive are packed as single bytes (0/1) rather than boolean[].
- The class implements AutoCloseable; close() calls arena.close().
- Deliberately left on-heap: the TwoLevelBitSet occupancy bitmaps, the TLongIntHashMap orderId index, 
and the TIntArrayStack free-slot pool. These scale with live orders or bits per level, 
not with the full per-slot capacity, so they're small relative to the per-order-slot arrays - moving only 
the large flat per-slot arrays.

Why this can help:

- Less GC root-scanning surface. These arrays are large, long-lived, and touched on every single 
operation - exactly the profile that costs the most in GC pause/scan time when kept on-heap.
- Deterministic memory release. close() hands the memory back to the OS immediately, 
rather than waiting on a GC cycle to reclaim a book that's no longer needed - useful for a system 
that creates/destroys many books (e.g., one per instrument) over its lifetime.
- Opens the door to zero-copy sharing — mmap'ing the book's memory to another process, 
or handing it directly to a native matching engine - without ever copying data across a language/process boundary.
V7 doesn't exercise this, but it's the reason this pattern shows up in real trading systems: 
the memory layout is already exactly what a native reader would expect.

New cost: every field access now goes through a MemorySegment accessor call instead of a JIT-friendly 
array bounds-checked load/store. Whether this is faster or slower than on-heap arrays in practice depends 
on JIT's ability to optimize MemorySegment access patterns as well as it does plain arrays.

## How TwoLevelBitSet Works

TwoLevelBitSet answers "what's the next occupied price level?" without ever scanning the full price range 
one bit at a time. It does this with two stacked bitmaps instead of one.

The structure
```java
private final long[] base;      // base[i>>6], bit (i&63)   -> one bit per price index
private final long[] summary;   // summary[w>>6], bit (w&63) -> one bit per BASE WORD
```
- base is a standard bitmap: bit i set means price index i has at least one resting order.
- summary is a bitmap of the bitmap: bit w set means "base[w] is non-zero" - i.e., 
that whole 64-price-index chunk has at least one occupied level somewhere in it.

So a plain long[] bitmap over, say, 640,000 price levels needs 10,000 base words. 
Without a summary layer, if the book is sparse (only a few levels occupied, spread far apart), 
finding the next occupied level in the worst case means stepping through thousands of all-zero words one at a time. 

Setting and clearing a bit
```java
public void set(int idx) {
    int word = idx >>> 6;
    long before = base[word];
    base[word] = before | (1L << (idx & 63));
    if (before == 0) {
        summary[word >>> 6] |= (1L << (word & 63));   // word just went from empty -> occupied
    }
}

public void clear(int idx) {
    int word = idx >>> 6;
    base[word] &= ~(1L << (idx & 63));
    if (base[word] == 0) {
        summary[word >>> 6] &= ~(1L << (word & 63));  // word just went from occupied -> empty
    }
}
```
Both methods only touch the summary bit when the base word's occupancy changes state. 
If a word already has other bits set, flipping one more bit inside it doesn't change whether that word "has something," so the summary bit stays untouched. 
This keeps set/clear O(1) with no unnecessary summary scans.

Finding the next occupied level:

This is the operation the whole structure exists for - e.g. after the best bid empties, 
bestBidIdx = bidBits.highestSetAtOrBelow(idx - 1) needs to find the next-best occupied price fast.

```java
public int lowestSetAtOrAbove(int from) {
    if (from < 0) {
        from = 0;
    }
    if (from >= size) {
        return -1;
    }

    int word = from >>> 6;
    long masked = base[word] & maskAtOrAbove(from & 63);
    if (masked != 0) {
        return (word << 6) + lowestBit(masked);        // found within the same base word
    }

    int nextWord = summaryLowestAtOrAbove(word + 1);    // jump using the summary layer
    if (nextWord == -1) {
        return -1;
    }
    return (nextWord << 6) + lowestBit(base[nextWord]);
}
```
Walking through what happens on a call like lowestSetAtOrAbove(150):

- Check the current word first. word = 150 >>> 6 = 2. Mask off bits below position 150 & 63 = 22 in base[2], 
using maskAtOrAbove(22). If anything survives the mask, the answer is right there — return it immediately. 
This is the fast path for a dense book, where the very next bit is usually nearby.

- Only if the current word is exhausted, consult the summary. summaryLowestAtOrAbove(3) scans the summary bitmap - not the base 
bitmap — for the next word that has anything set at all:
```java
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
```

This mirrors the same masked-word-then-linear-scan pattern, just one level up.

Once the summary points at a non-empty base word, jump straight to it and extract the lowest set bit - no need to re-scan; 
the summary already proved that word is non-zero.

Bit-manipulation helpers:

The mask and bit-extraction helpers are what make each word check O(1) instead of a 64-iteration loop.

```java
private static long maskAtOrAbove(int bit) {
    return ~0L << bit;
}
```
~0L is all 1-bits. Shifting left by bit zeroes out everything below that position. maskAtOrAbove(3) → ...11111000 — keeps bits 3 and up, discards 0–2.

```java
private static int lowestBit(long word) {
    return Long.numberOfTrailingZeros(word);
}
```
For word = ...00010100 (bits 2 and 4 set), numberOfTrailingZeros returns 2 — a single CPU instruction on most platforms (TZCNT/BSF), not a loop.

The downward direction (highestSetAtOrBelow) is the mirror image: 
maskAtOrBelow keeps only the low bits, and highestBit uses Long.numberOfLeadingZeros to find 
the most-significant set bit — with a special case for maskAtOrBelow(63), since 1L << 64 wraps to 1L << 0 in Java rather than 
overflowing to zero, so "everything is at or below bit 63" is handled by returning -1L directly instead of computing it.

Why stop at two levels

The Javadoc notes a third level (a summary-of-the-summary) would repeat the same 64x trick again, 
forming a van Emde Boas–style tree of bitmaps but two levels is the point for the realistic range sizes this order book targets.

## References
- Limit Order Book Implementation in Java — https://medium.com/@mhfizt/limit-order-book-implementation-in-java-dd39821e5a4f
- Limit-Order-Book (C++) — https://github.com/brprojects/Limit-Order-Book
- FPGA Order Book — https://www.digikey.com/en/maker/projects/fpga-order-book/46471a27ce384f219553f1e62ec27e25
- GNU Trove — https://github.com/misberner/trove
- Oracle: Autoboxing and Unboxing — https://web.mit.edu/java_v1.5.0_22/distrib/share/docs/guide/language/autoboxing.html
- exchange-core (Ahrvo) — https://github.com/Ahrvo-Trading-Systems/exchange-core
- exchange-core (benchmarks) — https://github.com/yashar2004/exchange-core
- InfoQ: Martin Thompson on Mechanical Sympathy — https://www.infoq.com/disruptor/interviews
- LMAX Disruptor conference deck — https://www.slideshare.net/slideshow/the-edge-2012-disruptor-guy-raz-nir-published/22790571
- Oracle Docs: Memory Segments and Arenas — https://docs.oracle.com/en/java/javase/22/core/memory-segments-and-arenas.html
- Oracle Docs: Foreign Function and Memory API — https://docs.oracle.com/en/java/javase/25/core/foreign-function-and-memory-api.html
- InfoQ: JEP 454 finalized for JDK 22 — https://www.infoq.com/news/2023/10/foreign-function-and-memory-api/
- InfoQ: JEP 456 — Removing Unsafe Methods — https://www.infoq.com/news/2024/06/jep-456-removing-unsafe-methods
- TradingEngine-Ultra-Low-Latency (C++) — https://github.com/jacklu2030/TradingEngine-Ultra-Low-Latency
- US Patent: Multi-market order book consolidation — https://patents.google.com/patent/US12406299
