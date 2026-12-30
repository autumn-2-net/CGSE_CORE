// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** JumpDensePairProbe-5fba14ce7f79. A balanced binary point has no improving pair. */
public final class JumpDensePairProbe {
    public static void main(String[] args) {
        int n = 128;
        var lo = new BigInteger[n];
        var hi = new BigInteger[n];
        Arrays.fill(lo, BigInteger.ZERO);
        Arrays.fill(hi, BigInteger.ONE);
        var start = lo.clone();
        Arrays.fill(start, 0, 64, BigInteger.ONE);
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        for (int j = 0; j < 64; j++) {
            var terms = new LinkedHashMap<Integer, BigInteger>();
            for (int i = 0; i < n; i++) terms.put(i, BigInteger.valueOf(j % 2 == 0 ? 1 : -1));
            rows.add(new ExactLinearProgram.Constraint(terms, BigInteger.valueOf(j % 2 == 0 ? 63 : -65)));
        }
        var budget = new PlanningBudget(0, 20_000_000, 128L << 20, () -> false, System::nanoTime);
        long peak = 0;
        try (var root = new CountJumpActivity(rows, lo, hi, budget, start)) {
            while (root.indexing()) root.indexRow();
            // The exchange cursor shares the index but must never mutate its owner.
            // Charge enough for even an unshared copy before creating the scout.
            long bytes = budget.reservedBytes();
            budget.reserve(bytes);
            var point = new CountJumpActivity(root, bytes);
            try (var scout = new CountJump(point)) {
                // max(0, sum - 63) + max(0, 65 - sum) is at least two.
                // At sum=64 the initial point already attains the minimum.
                boolean done;
                do {
                    long before = budget.searchWork();
                    done = scout.step();
                    peak = Math.max(peak, budget.searchWork() - before);
                    if (peak > 65_536 || !Arrays.equals(point.values, start) || point.moves != 0 ||
                            point.violation != 64 || point.violated.cardinality() != 64)
                        throw new AssertionError("Invalid tentative move or unbounded step " + peak);
                } while (!done);
                if (scout.counts() != null || scout.paused() || point.pendingScores())
                    throw new AssertionError("Incomplete pair pass or phantom witness");
                // Exhaust all 8128 candidate pairs against the same immutable point.
                for (int i = 0; i < n; i++) {
                    if (point.target(i) == null || point.gain(i) != 0)
                        throw new AssertionError("Missing or stale flip " + i);
                    for (int j = i + 1; j < n; j++) {
                        long before = budget.searchWork();
                        if (point.improvingPair(i, j) || budget.searchWork() - before > 65_536)
                            throw new AssertionError("Invalid pair " + i + " " + j);
                    }
                }
            }
            if (!Arrays.equals(root.values, start) || root.moves != 0 ||
                    root.violation != 64 || root.violated.cardinality() != 64)
                throw new AssertionError("Owner changed during exchange");
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("Leak");
        System.out.println("PASS dense128, 64 rows, 8128 pairs, peak step work=" + peak);
    }
}
