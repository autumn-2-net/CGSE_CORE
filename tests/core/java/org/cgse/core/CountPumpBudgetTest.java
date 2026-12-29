// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/**
 * An exact optimal projection has already produced a binary point at the
 * request work limit. This is only a count witness, not an executable plan.
 */
public final class CountPumpBudgetTest {
    static final BigInteger Z = BigInteger.ZERO, O = BigInteger.ONE;
    static long sample(boolean half, int n, long cap, boolean enough, boolean trace) {
        var b = new PlanningBudget(0, cap, 1_000_000, 0, 64L << 20, () -> false, System::nanoTime);
        if (trace) b.enableMetrics();
        var low = new BigInteger[n];
        var high = new BigInteger[n];
        var point = new ExactRational[n];
        Arrays.fill(low, Z);
        Arrays.fill(high, O);
        var weight = half ? BigInteger.TWO : O;
        Arrays.fill(point, new ExactRational(O, BigInteger.valueOf(n).multiply(weight)));
        var terms = new LinkedHashMap<Integer, BigInteger>();
        for (int i = 0; i < n; i++) terms.put(i, weight.negate());
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        rows.add(new ExactLinearProgram.Constraint(terms, O.negate()));
        if (half) {
            terms.replaceAll((k, v) -> weight);
            rows.add(new ExactLinearProgram.Constraint(terms, O));
        }
        try (var pump = new CountFeasibilityPump(rows, low, high, point, b)) {
            try {
                while (!pump.step()) {}
                if (!enough && !half) throw new AssertionError("missing interruption");
            } catch (PlanningBudget.Exhausted stop) {
                if (stop.limit() != PlanningBudget.Limit.SEARCH_LIMIT || enough) throw stop;
            }
            var answer = pump.counts();
            if (half || !enough) {
                // 2*sum(x)=1 has a fractional relaxation but no integer solution.
                if (answer != null) throw new AssertionError("unpaid or fractional projection escaped");
            } else check(answer);
            if (trace && b.pipelineMetrics().costs().isEmpty())
                 throw new AssertionError("projection was not attributed");
             return b.searchWork();
        } finally {
            if (b.reservedBytes() != 0) throw new AssertionError("leak " + b.reservedBytes());
        }
    }

    static void check(BigInteger[] answer) {
        if (answer == null || !Arrays.stream(answer).allMatch(x -> O.equals(x) || Z.equals(x))
                || Arrays.stream(answer).filter(O::equals).count() != 1)
            throw new AssertionError("exact optimal binary projection lost");
    }
    public static void main(String[] args) {
        for (boolean trace : new boolean[]{false, true}) for (int n : new int[]{8, 16}) {
            long paid = sample(false, n, n == 8 ? 32_768 : 120_000, true, trace);
            sample(false, n, paid, true, trace);
            sample(false, n, paid - 1, false, trace);
            sample(true, n, paid, false, trace);
        }
    }
}
