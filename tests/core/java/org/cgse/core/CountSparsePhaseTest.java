// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import static java.math.BigInteger.valueOf;

/** Check bounded phase I, including changes of sign of the RHS on a saved
 * matrix. Enumerate the vertices with integer determinants, independently
 * of either simplex implementation. */
public final class CountSparsePhaseTest {
    private record Row(long a, long b, long c) {
        ExactLinearProgram.Constraint constraint() {
            var terms = new LinkedHashMap<Integer, BigInteger>();
            if (a != 0) terms.put(0, valueOf(a));
            if (b != 0) terms.put(1, valueOf(b));
            return new ExactLinearProgram.Constraint(terms, valueOf(c));
        }
    }

    public static void main(String[] args) {
        var random = new Random(20122419L);
        int feasible = 0;
        for (int iteration = 0; iteration < 320; iteration++) {
            int p = random.nextInt(17) - 8, q = random.nextInt(17) - 8;
            int x = random.nextInt(9), y = random.nextInt(9);
            var costs = new BigInteger[]{valueOf(p), valueOf(q)};
            var rows = new ArrayList<>(List.of(new Row(1, 0, 8), new Row(0, 1, 8),
                    new Row(-1, 0, 0), new Row(0, -1, 0)));
            var bounds = Set.copyOf(rows);
            for (int j = 0; j < 12; j++) {
                int a = random.nextInt(13) - 6, b = random.nextInt(13) - 6;
                if (a == 0 && b == 0) b = 1;
                rows.add(new Row(a, b, a * x + b * y + random.nextInt(3)));
            }
            Collections.shuffle(rows, random);
            var budget = new PlanningBudget(0, 1_000_000, 4L << 20, () -> false, System::nanoTime);
            try (var session = new CountNumericRelaxation.Session()) {
                for (int trial = 0; trial < 4; trial++) {
                    if (trial != 0) {
                        for (int i = 0; i < rows.size(); i++) {
                            var r = rows.get(i);
                            if (bounds.contains(r)) continue;
                            long c = trial == 1 ? r.c + 1 : trial == 2 ? random.nextInt(11) - 7 : 0;
                            rows.set(i, new Row(r.a, r.b, c));
                        }
                    }
                    var target = optimum(rows, p, q);
                    var constraints = rows.stream().map(Row::constraint).toList();
                    check(rows, p, q, target, session.solve(2, constraints, costs, budget));
                    try (var projection = new CountNumericRelaxation.Projection(budget, true)) {
                        check(rows, p, q, target, projection.solveDense(constraints, costs));
                    }
                    if (target != Double.NEGATIVE_INFINITY) feasible++;
                }
            }
            if (budget.reservedBytes() != 0) throw new AssertionError("Leaked basis");
        }
        if (feasible < 960 || feasible == 1280) throw new AssertionError("Lost phase-I coverage " + feasible);
        System.out.println("CountSparsePhaseTest PASS feasible=" + feasible + "/1280");
    }

    private static void check(List<Row> rows, long p, long q, double target, CountNumericRelaxation.Result answer) {
        if (answer == null) throw new AssertionError("No proposal for " + rows);
        if (target == Double.NEGATIVE_INFINITY) {
            if (!answer.phaseOneInfeasible() || answer.point() != null)
                throw new AssertionError("Accepted infeasible polygon");
            return;
        }
        var pt = answer.point();
        if (answer.phaseOneInfeasible() || pt == null || !(Math.abs(p * pt[0] + q * pt[1] - target) < 1e-6))
            throw new AssertionError("Objective changed " + target + " vs " + Arrays.toString(pt));
        for (var r : rows) {
            if (!(r.a * pt[0] + r.b * pt[1] <= r.c + 1e-6)) throw new AssertionError("Invalid row " + r);
        }
    }

    private static double optimum(List<Row> rows, long p, long q) {
        double best = Double.NEGATIVE_INFINITY;
        for (var r : rows) {
            next: for (var s : rows) {
                long d = r.a * s.b - r.b * s.a;
                if (d <= 0) continue;
                long x = r.c * s.b - r.b * s.c;
                long y = r.a * s.c - r.c * s.a;
                for (var other : rows) {
                    if (other.a * x + other.b * y > other.c * d) continue next;
                }
                best = Math.max(best, (double) (p * x + q * y) / d);
            }
        }
        return best;
    }
}
