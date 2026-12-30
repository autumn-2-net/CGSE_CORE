// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
// Maintained from NeighborhoodReviewProbe-c678a2f9110c. The original is archived in probes/java.
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

public final class NeighborhoodReviewProbe {
    private static BigInteger b(long v) { return BigInteger.valueOf(v); }

    private static void dense() {
        var terms = new LinkedHashMap<Integer, BigInteger>();
        for (int i = 0; i < 256; i++) terms.put(i, BigInteger.ONE);
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        for (int i = 0; i < 1024; i++) rows.add(new ExactLinearProgram.Constraint(terms, b(256)));
        var lower = new BigInteger[256];
        var upper = new BigInteger[256];
        var point = new ExactRational[256];
        Arrays.fill(lower, b(0));
        Arrays.fill(upper, b(2));
        Arrays.fill(point, new ExactRational(BigInteger.ONE, b(2)));
        var model = new RepairSchedulingProbe.Model(rows, lower, upper, point);
        for (long limit : new long[]{65536, 1_000_000, 10_000_000}) {
            // The caller now owns the old local allowance. Require the
            // ranking scan to yield, then resume the same cursor.
            long allowance = Math.min(131072, limit / 16);
            var budget = new PlanningBudget(0, limit, 128L << 20, () -> false, System::nanoTime);
            var owner = new AnytimeQueue.Route(new AnytimeQueue(budget).add(model), null);
            try (var search = model.repair(budget)) {
                boolean done;
                try (var turn = owner.enter(allowance * PlanningBudget.WORK_SCALE)) {
                    do { done = search.step(); } while (!done && !turn.yielded());
                }
                if (budget.nodes() > allowance || budget.nodes() == 0)
                    throw new AssertionError("Unbounded preparation: " + budget.nodes() + " / " + allowance);
                if (!done && search.counts() != null) throw new AssertionError("Unverified count");
                try {
                    while (!done) done = search.step();
                } catch (PlanningBudget.Exhausted stop) {
                    if (stop.limit() != PlanningBudget.Limit.SEARCH_LIMIT) throw stop;
                }
                var answer = search.counts();
                if (answer != null && !model.valid(answer)) throw new AssertionError("Invalid dense witness");
            }
            if (budget.reservedBytes() != 0) throw new AssertionError("Dense leak");
        }
    }

    private static void relaxed() {
        var rows = List.of(new ExactLinearProgram.Constraint(Map.of(0, b(2), 1, b(-37)), b(1)),
                new ExactLinearProgram.Constraint(Map.of(0, b(-2), 1, b(37)), b(-1)));
        var lo = new BigInteger[]{b(0), b(0)};
        var hi = new BigInteger[]{b(128), null};
        var point = new ExactRational[]{new ExactRational(b(1), b(2)), ExactRational.ZERO};
        var b = new PlanningBudget(0, 5_000_000, 128L << 20, () -> false, System::nanoTime);
        var model = new RepairSchedulingProbe.Model(rows, lo, hi, point);
        try (var search = model.repair(b)) {
            while (!search.step()) {}
            if (search.counts() == null || !model.valid(search.counts()))
                throw new AssertionError("Unbounded-domain congruence missed");
        }
        if (b.reservedBytes() != 0) throw new AssertionError("Relaxed leak");
    }

    public static void main(String[] args) {
        dense();
        relaxed();
    }
}
