// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** Receipt after the last available batch choice, including a pending last match. */
public final class CountBatchCloseTest {
    static final long WIDE = 1_000_000;

    public static void main(String[] args) {
        long paid = run(false, WIDE, false, false);
        if (paid <= 0 || paid >= WIDE) throw new AssertionError("No exact completion boundary");
        for (boolean shared : new boolean[] {false, true}) {
            run(false, paid, shared, false);
            run(false, paid - 1, shared, true);
        }
        run(true, WIDE, false, false);
    }

    private static long run(boolean last, long units, boolean shared, boolean shortByOne) {
        // Each mill has a single ore lot. Pair neighboring small and large mills in registry order.
        int n = last ? 8 : 18;
        int need = last ? 5 : 31;
        var low = new BigInteger[n];
        var high = new BigInteger[n];
        Arrays.fill(low, BigInteger.ZERO);
        Arrays.fill(high, BigInteger.ONE);
        var output = new LinkedHashMap<Integer, BigInteger>();
        var consumption = new LinkedHashMap<Integer, BigInteger>();
        for (int i = 0; i < n; i++) {
            int batchSize = (i & 1) == 0 ? 2 : !last ? 11 : i + 1 == n ? 5 : 19;
            output.put(i, BigInteger.valueOf(batchSize));
            consumption.put(i, BigInteger.valueOf(-batchSize));
        }
        // Same amount must cover the plate demand and fit the available ore.
        var rows = List.of(new ExactLinearProgram.Constraint(output, BigInteger.valueOf(need)),
                new ExactLinearProgram.Constraint(consumption, BigInteger.valueOf(-need)));
        var budget = new PlanningBudget(0, shared ? WIDE : units, 64L << 20, () -> false, System::nanoTime);
        try (var search = new CountMeetInMiddle(rows, low, high, budget)) {
            boolean transferred = false;
            try {
                while (!search.step()) {
                    if (shared && !transferred && search.progress() > 0) {
                        budget.charge(WIDE - units);
                        transferred = true;
                    }
                }
            } catch (PlanningBudget.Exhausted e) {
                if (!shortByOne || e.limit() != PlanningBudget.Limit.SEARCH_LIMIT) throw e;
                if (search.counts() != null || search.infeasible())
                    throw new AssertionError("Unfinished table escaped as a result");
                return budget.searchWork();
            }
            if (last) {
                var expected = low.clone();
                expected[n - 1] = BigInteger.ONE;
                if (search.infeasible() || !Arrays.equals(expected, search.counts()))
                    throw new AssertionError("Last valid mill choice skipped");
            } else if (shortByOne || search.counts() != null || !search.infeasible() || shared != transferred) {
                throw new AssertionError("Plate count proof failed at the actual completion boundary");
            }
            return budget.searchWork();
        } finally {
            if (budget.reservedBytes() != 0) throw new AssertionError("retained bytes " + budget.reservedBytes());
        }
    }
}
