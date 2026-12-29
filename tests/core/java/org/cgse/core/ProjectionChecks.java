// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;

/** Request-level cutoffs and independent checks common to demand proposal families. */
final class ProjectionChecks {
    private ProjectionChecks() {}

    static BigInteger[] solve(int variables, List<ExactLinearProgram.Constraint> rows, long work, long bytes,
                               boolean wide, BigInteger[] initial) {
        return run(variables, rows, work, bytes, wide, initial, null);
    }

    static void cancel(int variables, List<ExactLinearProgram.Constraint> rows, boolean wide) {
        // Locate two interruption points from the unmodified run, including a late cancellation.
        int[] steps = {0};
        run(variables, rows, 2_000_000, 64L << 20, wide, null, steps);
        if (steps[0] < 2) throw new AssertionError("No resumable steps");
        for (int stop : new int[]{steps[0] / 2, steps[0] - 1}) {
            var flag = new AtomicBoolean();
            var budget = new PlanningBudget(0, 2_000_000, 64L << 20, flag::get, System::nanoTime);
            try (var p = create(variables, rows, budget, wide)) {
                for (int i = 0; i < stop; i++) if (p.step()) throw new AssertionError("Unstable interruption point");
                flag.set(true);
                try {
                    while (!p.step()) {}
                    throw new AssertionError("Cancellation ignored");
                } catch (CancellationException expected) {
                    if (p.result() != null) throw new AssertionError("Cancelled proposal exposed incomplete counts");
                }
            }
            if (budget.reservedBytes() != 0) throw new AssertionError("Cancelled proposal retained workspace");
        }
    }

    private static CountDemandProjection create(int variables, List<ExactLinearProgram.Constraint> rows,
                                                 PlanningBudget budget, boolean wide) {
        return wide ? new CountDemandProjection(variables, rows, budget, 512, true)
                : new CountDemandProjection(variables, rows, budget);
    }

    private static BigInteger[] run(int variables, List<ExactLinearProgram.Constraint> rows, long work, long bytes,
                                    boolean wide, BigInteger[] initial, int[] steps) {
        var original = List.copyOf(rows);
        var budget = new PlanningBudget(0, work, bytes, () -> false, System::nanoTime);
        BigInteger[] point = null;
        try (var p = create(variables, rows, budget, wide)) {
            if (initial != null) p.repairFrom(initial);
            while (!p.step()) if (steps != null) steps[0]++;
            point = p.result();
            if (budget.searchWork() > work) throw new AssertionError("Request limit bypassed");
        } catch (PlanningBudget.Exhausted stop) {
            if (stop.limit() != PlanningBudget.Limit.SEARCH_LIMIT || budget.searchWork() <= work) throw stop;
        }
        if (!rows.equals(original)) throw new AssertionError("Original inequalities modified");
        if (budget.reservedBytes() != 0 || budget.peakBytes() > bytes) throw new AssertionError("Workspace accounting");
        if (point != null) {
            if (budget.searchWork() == 0 || point.length != variables || Arrays.stream(point).anyMatch(v -> v.signum() < 0))
                throw new AssertionError("Uncharged or invalid point");
            for (var row : original) {
                var total = BigInteger.ZERO;
                for (var term : row.terms().entrySet())
                    total = total.add(term.getValue().multiply(point[term.getKey()]));
                if (total.compareTo(row.upper()) > 0) throw new AssertionError("Invalid proposal " + row);
            }
        }
        return point;
    }
}
