// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import static java.math.BigInteger.*;

/** A numerical projection must preserve every coefficient and reapply changed lower-bound offsets. */
public final class CountLpProjectionRowsTest {
    public static void main(String[] args) {
        for (boolean fixed : new boolean[] {false, true}) {
            long work = wide(fixed, false, 1_000_000);
            if (wide(fixed, true, work) != work) throw new AssertionError("projection restarted");
        }
        int calls = 0;
        for (int n = 3; n <= 9; n++) {
            for (int offset = 0; offset < 2; offset++) {
                var p = new BigInteger[n];
                var upper = new LinkedHashMap<Integer, BigInteger>();
                BigInteger sum = ZERO;
                for (int i = n - 1; i >= 0; i--) {
                    p[i] = valueOf((long) offset * (i + 2) + 1);
                    var weight = valueOf(i + 1);
                    upper.put(i, weight);
                    sum = sum.add(p[i].multiply(weight));
                }
                // Individual minimum requirements together with the weighted
                // capacity force the unique point p, including in the LP.
                var rows = new ArrayList<ExactLinearProgram.Constraint>();
                rows.add(new ExactLinearProgram.Constraint(upper, sum));
                for (int i = n - 1; i >= 0; i--)
                    rows.add(new ExactLinearProgram.Constraint(Map.of(i, ONE.negate()), p[i].negate()));
                rows.add(new ExactLinearProgram.Constraint(Map.of(1, TWO, 0, ONE.negate()), p[1].multiply(TWO).subtract(p[0])));
                upper.clear();
                var budget = new PlanningBudget(0, 1_000_000, 32L << 20, () -> false, System::nanoTime);
                budget.start();
                try (var session = new CountLpLearning.Session(true)) {
                    for (int fixed = -2; fixed <= n; fixed++) {
                        var lo = new BigInteger[n];
                        var hi = new BigInteger[n];
                        for (int i = 0; i < n; i++) {
                            lo[i] = fixed == -2 ? ZERO : p[i].subtract(ONE);
                            hi[i] = p[i].add(TWO);
                            if (i == fixed) lo[i] = hi[i] = p[i];
                        }
                        try (var hints = new CountLpHint.Session();
                             var hint = hints.start(rows, lo, hi, budget);
                             var result = session.solve(rows, lo, hi, budget)) {
                            if (hint == null || hint.point == null || result == null || !Arrays.equals(p, result.integerPoint))
                                throw new AssertionError("Lost exact projection " + n + "/" + offset + "/" + fixed);
                            for (int i = 0; i < n; i++) {
                                if (!Double.isFinite(hint.point[i]) || Math.abs(hint.point[i] - p[i].doubleValue()) > 1e-7)
                                    throw new AssertionError("Incorrect finite hint");
                            }
                            calls++;
                        }
                    }
                }
                if (budget.reservedBytes() != 0) throw new AssertionError("Projection leak");
            }
        }
        System.out.println("Projected rows: " + calls + " independent point checks across shifts and fixed columns");
    }
    // The same original dimensions can leave either two free columns or
    // a large sparse model. Both must recover offsets under the same cap.
    private static long wide(boolean fixed, boolean sliced, long cap) {
        int n = 640;
        var low = new BigInteger[n];
        var high = new BigInteger[n];
        var expected = new double[n];
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        var total = new LinkedHashMap<Integer, BigInteger>();
        BigInteger sum = ZERO;
        for (int i = 0; i < n; i++) {
            var required = i % 37 == 0 ? valueOf(3) : TWO;
            boolean lock = fixed && i != 0 && i != n - 1;
            low[i] = lock ? required : TWO;
            high[i] = lock ? required : valueOf(3);
            expected[i] = required.doubleValue();
            rows.add(new ExactLinearProgram.Constraint(Map.of(i, ONE.negate()), required.negate()));
            rows.add(new ExactLinearProgram.Constraint(Map.of(i, ONE), valueOf(3)));
            sum = sum.add(required);
            total.put(i, ONE);
        }
        rows.add(new ExactLinearProgram.Constraint(total, sum));
        var budget = new PlanningBudget(0, cap, cap, 0, 3L << 20, () -> false, () -> 1L);
        try (var hints = new CountLpHint.Session()) {
            var point = sliced ? LpTurns.visit(budget, () -> hints.start(rows, low, high, budget)) :
                    hints.start(rows, low, high, budget);
            while (point == null && hints.pending()) point = sliced ? LpTurns.visit(budget, hints::resume) : hints.resume();
            try (var result = point) {
                if (result == null || !Arrays.equals(result.point, expected))
                    throw new AssertionError("wide projection fixed=" + fixed + " sliced=" + sliced);
            }
            return budget.searchWork();
        } finally {
            if (budget.reservedBytes() != 0) throw new AssertionError("wide projection leaked");
        }
    }
}
