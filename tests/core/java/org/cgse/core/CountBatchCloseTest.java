// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** Receipt after the last available batch choice, including a pending last match. */
public final class CountBatchCloseTest {
    static final long WIDE = 1_000_000;

    public static void main(String[] args) {
        for (String mode : args.length == 0 ? "retained direct shared retainedold directold short last".split(" ") : args) sample(mode);
        System.out.println("CountBatchCloseTest PASS");
    }

    private static void sample(String mode) {
        boolean next = !mode.contains("old");
        boolean kept = !mode.contains("direct") && !mode.contains("short");
        if (mode.contains("last")) {
            run(next, kept, true, WIDE, false, false);
            return;
        }
        long paid = run(next, kept, false, WIDE, mode.contains("shared"), false);
        if (paid < 1025) throw new AssertionError("fixture lost its natural grant");
        if (mode.contains("short")) run(next, false, false, paid - 1, false, true);
        else run(next, kept, false, paid, mode.contains("shared"), false);
    }

    private static long run(boolean next, boolean kept, boolean last, long units, boolean shared, boolean shortByOne) {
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
        var budget = new PlanningBudget(0, WIDE, WIDE, 0, 64L << 20, () -> false, System::nanoTime, next);
        long paid = -1;
        try (var search = new CountMeetInMiddle(rows, low, high, budget, shared ? WIDE : units)) {
            if (kept) search.retained();
            boolean funded = !shared;
            boolean stopped = false;
            try {
                while (!stopped) {
                    stopped = search.step();
                    if (!funded && search.progress() > 0) {
                        // Match the selected backend, then let a sibling take
                        // the remainder before the final slice.
                        budget.charge(WIDE - units);
                        funded = true;
                    }
                    // 5 distinct small-batch totals after complementation and 512 large-batch probes.
                    if (!last && paid < 0 && search.progress() == 517) paid = shared ? budget.nodes() : search.work();
                }
            } catch (PlanningBudget.Exhausted e) {
                if (!shared) throw e;
            }
            System.out.println("next=" + next + " retained=" + kept + " units=" + units + " paid=" + paid +
                    " work=" + search.work() + " progress=" + search.progress() + " paused=" + search.paused() +
                    " proof=" + search.infeasible() + " stopped=" + stopped);
            if (last) {
                // The last lookup has selected a nonempty bucket. Its match still has to be read.
                var expected = low.clone();
                expected[n - 1] = BigInteger.ONE;
                if (search.infeasible() || !Arrays.equals(expected, search.counts()))
                    throw new AssertionError("last valid mill choice skipped");
            } else if (search.counts() != null || search.infeasible() == shortByOne || !stopped || search.paused()) {
                // 2x+11y=31 forces y=1 and x=10, but each family has only 9 lots.
                throw new AssertionError("completed plate count proof not handed over at the correct boundary");
            }
            return paid;
        } finally {
            if (budget.reservedBytes() != 0) throw new AssertionError("retained bytes " + budget.reservedBytes());
        }
    }
}
