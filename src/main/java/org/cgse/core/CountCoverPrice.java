// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.HashMap;
import java.util.Map;

/**
 * Minimum price of reaching one residual demand. Bits refer to this row,
 * in nondecreasing price per unit. The enclosing search owns the workspace.
 */
final class CountCoverPrice {
    record Solution(long cost, long selected) {}
    private record Key(long available, int needed) {}

    private static final long ENTRY_BYTES = 192;
    private final Map<Key, Solution> cache = new HashMap<>();
    private final PlanningBudget budget;
    private final int[] weights, costs, cheapest;
    private final long[] conflicts;
    private final long[] available, selected;
    private final int[] needed, spent, supply;
    private final long infinity;
    private int depth;
    private long best, witness;
    private long unweighed;
    private Key key;
    private long reserved;

    CountCoverPrice(int[] weights, int[] costs, long[] conflicts, int capacity, PlanningBudget budget) {
        this.weights = weights;
        this.costs = costs;
        this.conflicts = conflicts;
        this.budget = budget;
        infinity = (long) capacity + 1;
        int n = weights.length + 1;
        cheapest = new int[n];
        cheapest[n - 1] = Integer.MAX_VALUE;
        for (int i = n - 2; i >= 0; i--) cheapest[i] = Math.min(costs[i], cheapest[i + 1]);
        available = new long[n];
        selected = new long[n];
        needed = new int[n];
        spent = new int[n];
        supply = new int[n];
    }

    // Only fully minimized subproblems are cached. One caller owns the
    // current mask and demand until the exact minimum is available.
    Solution solve(long mask, int demand) {
        if (key == null) {
            budget.cacheScan();
            var next = new Key(mask, demand);
            var result = cache.get(next);
            if (result != null) return result;
            key = next;
            depth = 0;
            best = infinity;
            witness = 0;
            available[0] = unweighed = mask;
            needed[0] = demand;
            supply[0] = 0;
            if (!budget.continueTurn()) return null;
        } else if (key.available != mask || key.needed != demand) {
            throw new IllegalStateException("Pending cover uses different inputs");
        }
        do {
            if (unweighed != 0) weigh();
            else {
                budget.charge(1);
                visit();
                if (depth < 0) return finish();
            }
        } while (budget.continueTurn());
        return null;
    }

    // The root sums its entire mask. A child inherits the parent's
    // remaining supply and subtracts only the newly excluded competitors.
    private void weigh() {
        int n = budget.scanBatch(Long.bitCount(unweighed));
        budget.operations(PlanningBudget.Operation.SCAN, 1, n);
        int total = 0;
        for (int i = 0; i < n; i++) {
            total += weights[Long.numberOfTrailingZeros(unweighed)];
            unweighed &= unweighed - 1;
        }
        supply[depth] += depth == 0 ? total : -total;
    }

    private void visit() {
        long options = available[depth];
        // Even ignoring all conflicts the remaining weight must
        // suffice. Otherwise a near-full demand can enumerate every
        // subset after a single exclusion.
        if (options == 0 || supply[depth] < needed[depth]) {
            depth--;
            return;
        }
        int i = Long.numberOfTrailingZeros(options);
        int price = costs[i], gain = weights[i];
        // The fractional cost at the cheapest remaining rate bounds
        // every continuation. All factors fit in 31 unsigned bits,
        // except the initial price sentinel which can reach 2^31.
        long left = best - spent[depth];
        if (left <= cheapest[i] || (long) price * needed[depth] >= left * gain) {
            depth--;
            return;
        }
        available[depth] = options & (options - 1);
        supply[depth] -= gain;
        long total = (long) spent[depth] + price;
        if (total >= best) return;
        long chosen = selected[depth] | (1L << i);
        if (gain >= needed[depth]) {
            best = total;
            witness = chosen;
            return;
        }
        long tail = available[depth] & ~conflicts[i];
        if (tail == 0 || total + cheapest[Long.numberOfTrailingZeros(tail)] >= best) return;
        int child = depth + 1;
        available[child] = tail;
        supply[child] = supply[depth];
        unweighed = available[depth] & conflicts[i];
        selected[child] = chosen;
        needed[child] = needed[depth] - gain;
        spent[child] = (int) total;
        depth = child;
    }

    private Solution finish() {
        var result = new Solution(best, witness);
        var completed = key;
        key = null;
        try {
            if (budget.tryCacheScan(1) && budget.tryReserveSpare(ENTRY_BYTES)) {
                reserved += ENTRY_BYTES;
                cache.put(completed, result);
            }
        } catch (PlanningBudget.Exhausted failure) {
            // A deadline first observed during optional retention cannot
            // revoke a finished minimum. Further search still checkpoints.
            if (failure.limit() != PlanningStatus.Stop.TIMEOUT) throw failure;
            budget.checkCancellation();
        }
        return result;
    }

    void release() {
        budget.release(reserved);
        reserved = 0;
        cache.clear();
    }
}
