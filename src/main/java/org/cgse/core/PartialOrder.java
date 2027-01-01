// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.function.Function;
import java.util.function.IntFunction;

/** Strong diamonds for sequential programs, including enabledness and inventory peaks. */
final class PartialOrder<K> implements AutoCloseable, PlanningBudget.Reclaimable {

    private final int size;
    private final IntFunction<SequenceSummary<K>> actions;
    private final PlanningBudget budget;
    // One long stores 32 two-bit decisions (unknown, dependent, independent).
    // A page covers 32 x 32 pairs but stores words only for queried rows.
    // The entire table migrates with one exclusively driven search cursor.
    private static final int SIDE = Long.SIZE / 2;
    private static final int ENTRY_BYTES = 64;

    private static final class Page {
        final long key;
        final Page prior;
        int mask;
        long[] words;

        Page(long key, int mask, long value, Page prior) {
            this.key = key;
            this.mask = mask;
            this.words = new long[]{value};
            this.prior = prior;
        }

        int slot(int bit) { return Integer.bitCount(mask & (bit - 1)); }
        long read(int bit) { return (mask & bit) == 0 ? 0 : words[slot(bit)]; }
        long bytes() { return 48L + 8L * words.length; }
    }

    private Map<Long, Page> pages;
    private Page last;
    private int count;
    private long memory, tableBytes;

    PartialOrder(List<SequenceSummary<K>> actions, PlanningBudget budget) {
        this(actions.size(), actions::get, budget);
    }

    PartialOrder(int size, IntFunction<SequenceSummary<K>> actions, PlanningBudget budget) {
        this.actions = actions;
        this.size = size;
        this.budget = budget;
    }

    private Page page(long key) {
        if (last == null || last.key == key) return last;
        if (pages != null) return pages.get(key);
        return last.prior != null && last.prior.key == key ? last.prior : null;
    }

    boolean independent(int a, int b) {
        if (a == b) return false;
        int i = Math.min(a, b), j = Math.max(a, b);
        // Number upper-triangular pages by column, including the diagonal.
        long column = j / SIDE;
        long key = column * (column + 1) / 2 + i / SIDE;
        int bit = 1 << (i % SIDE), shift = 2 * (j % SIDE);
        try {
            budget.cacheScan();
            var page = page(key);
            if (page != null) {
                long seen = page.read(bit) >>> shift & 3;
                if (seen != 0) return seen == 2;
            }
        } catch (RuntimeException failure) {
            budget.failedLookup("partial_order", failure);
            return commute(actions.apply(a), actions.apply(b), budget);
        }
        boolean safe = commute(actions.apply(a), actions.apply(b), budget);
        budget.prepareCache("partial_order", () -> remember(key, i, bit, (safe ? 2L : 1L) << shift));
        return safe;
    }

    private void remember(long key, int i, int bit, long value) {
        // Record the computed diamond only. A closure often queries
        // just one or two rows in every page across a large domain.
        budget.cacheScan();
        var page = page(key);
        if (page == null) {
            allocate(key, bit, value);
            return;
        }
        int slot = page.slot(bit);
        if ((page.mask & bit) != 0) {
            page.words[slot] |= value;
            return;
        }
        int used = Integer.bitCount(page.mask);
        if (used == page.words.length) {
            int remainingRows = size - 1 - (i / SIDE) * SIDE;
            int capacity = Math.min(used * 2, remainingRows);
            long bytes = 16L + 8L * capacity;
            if (!budget.tryReserveSpare(bytes)) return;
            try {
                budget.cacheScans(used);
                page.words = Arrays.copyOf(page.words, capacity);
                memory += 8L * (capacity - used);
                bytes = 16L + 8L * used;
            } finally { budget.release(bytes); }
        }
        if (slot < used) {
            budget.cacheScans(used - slot);
            System.arraycopy(page.words, slot, page.words, slot + 1, used - slot);
        }
        page.words[slot] = value;
        page.mask |= bit;
    }

    private void allocate(long key, int bit, long value) {
        budget.cacheScan();
        // Two pages fit without a directory. Keep paying for a grown
        // hash table after a partial trim until it can be detached.
        long table = count < 2 ? 0 : Math.max(tableBytes, 128L + 16L * (count + 1L));
        long entries = count < 2 ? 0 : count == 2 ? 3L * ENTRY_BYTES : ENTRY_BYTES;
        long bytes = 56L + entries + table - tableBytes;
        if (!budget.tryReserveSpare(bytes)) return;
        try {
            var created = new Page(key, bit, value, last);
            if (count >= 2) {
                if (pages == null) {
                    pages = new HashMap<>();
                    pages.put(last.key, last);
                    pages.put(last.prior.key, last.prior);
                }
                pages.put(key, created);
            }
            last = created;
            count++;
            memory += bytes;
            tableBytes = table;
            bytes = 0;
        } finally { if (bytes != 0) budget.release(bytes); }
    }

    @Override public void trim(long request, PlanningBudget.Pressure level) {
        if (level != PlanningBudget.Pressure.CACHE) return;
        while (last != null && budget.shortage(request) > 0) {
            budget.cacheScan();
            long bytes = last.bytes();
            if (pages != null) {
                if (count == 3) {
                    pages = null;
                    bytes += tableBytes + 3L * ENTRY_BYTES;
                    tableBytes = 0;
                } else {
                    pages.remove(last.key);
                    bytes += ENTRY_BYTES;
                }
            }
            last = last.prior;
            count--;
            memory -= bytes;
            budget.release(bytes);
        }
    }

    @Override public void close() {
        pages = null;
        last = null;
        count = 0;
        budget.release(memory);
        memory = tableBytes = 0;
    }

    BitSet after(BitSet sleeping, int action) {
        BitSet result = new BitSet();
        for (int i = sleeping.nextSetBit(0); i >= 0; i = sleeping.nextSetBit(i + 1)) {
            budget.operation(PlanningBudget.Operation.SCAN, 0);
            if (independent(i, action)) result.set(i);
        }
        return result;
    }

    /** A stubborn closure may span turns. The caller owns the marking
     * until the intersection with enabled actions is complete. In a
     * nondecreasing model it must also check visibility and the cycle proviso. */
    final class Closure {
        private final BitSet selected = new BitSet(), pending = new BitSet(), omitted, enabled;
        private final Function<K, BigInteger> stock;
        private final Set<K> external;
        private int left, action = -1, other;
        private Iterator<Map.Entry<K, BigInteger>> needs;
        private K missing;

        Closure(BitSet remaining, BitSet enabled, Function<K, BigInteger> stock, Set<K> external) {
            this.enabled = enabled;
            this.stock = stock;
            this.external = external;
            omitted = (BitSet) remaining.clone();
            left = enabled.cardinality();
            if (left > 0) include(enabled.nextSetBit(0));
        }

        private void include(int i) {
            selected.set(i);
            omitted.clear(i);
            pending.set(i);
            if (enabled.get(i)) left--;
        }

        BitSet step() {
            // Once all enabled actions are included no further inspection
            // can change the returned set.
            while (left > 0) {
                if (action < 0) {
                    action = pending.nextSetBit(0);
                    if (action < 0) break;
                    pending.clear(action);
                    other = omitted.nextSetBit(0);
                    missing = null;
                    if (!enabled.get(action)) needs = actions.apply(action).required().entrySet().iterator();
                }
                while (needs != null && needs.hasNext()) {
                    budget.charge(1);
                    var port = needs.next();
                    if (!external.contains(port.getKey()) && stock.apply(port.getKey()).compareTo(port.getValue()) < 0) {
                        missing = port.getKey();
                        needs = null;
                    }
                    if (budget.yieldRequested()) return null;
                }
                needs = null;
                while (other >= 0 && left > 0) {
                    budget.charge(1);
                    // An omitted action must commute with enabled members.
                    // For a disabled member include ALL ways to pay one missing port.
                    if (enabled.get(action) ? !independent(action, other) :
                            missing == null || actions.apply(other).delta(missing).signum() > 0) include(other);
                    other = omitted.nextSetBit(other + 1);
                    if (budget.yieldRequested()) return null;
                }
                action = -1;
            }
            selected.and(enabled);
            return selected;
        }
    }

    static boolean subset(BitSet left, BitSet right) {
        for (int i = left.nextSetBit(0); i >= 0; i = left.nextSetBit(i + 1)) if (!right.get(i)) return false;
        return true;
    }

    static <K> boolean commute(SequenceSummary<K> a, SequenceSummary<K> b, PlanningBudget budget) {
        // Only a nonzero change can affect another action's payment or
        // capacity. Returned catalysts with zero net effect remain covered
        // when the other action changes the same key.
        return preserves(a, b, false, budget) && preserves(b, a, true, budget);
    }

    private static <K> boolean preserves(SequenceSummary<K> a, SequenceSummary<K> b, boolean skipShared, PlanningBudget budget) {
        for (var port : a.delta().entrySet()) {
            budget.charge(1);
            K key = port.getKey();
            if (port.getValue().signum() == 0 || skipShared && b.delta(key).signum() != 0) continue;
            BigInteger need = a.required(key).max(b.required(key));
            // Equal net effects alone are insufficient: either action must
            // remain enabled when the other one fires first.
            if (!a.required(key).max(b.required(key).subtract(a.delta(key))).equals(need) ||
                    !b.required(key).max(a.required(key).subtract(b.delta(key))).equals(need))
                return false;
            BigInteger peak = a.peak(key).max(b.peak(key));
            // Also preserve arbitrary per-resource capacity constraints. Two
            // producers sharing a finite buffer are deliberately dependent.
            if (!a.peak(key).max(a.delta(key).add(b.peak(key))).equals(peak) ||
                    !b.peak(key).max(b.delta(key).add(a.peak(key))).equals(peak))
                return false;
        }
        return true;
    }
}
