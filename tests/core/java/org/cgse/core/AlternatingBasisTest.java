// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;

/** Independent cold objectives for the two alternating matrix families in the basis probes. */
public final class AlternatingBasisTest {
    private enum Bounds { CYCLIC, STABLE, PERTURBED }

    private static PlanningBudget budget(long bytes) {
        return new PlanningBudget(0, 1_000_000_000L, bytes, () -> false, () -> 0L);
    }

    private static List<ExactLinearProgram.Constraint> rows(int n, int face, int step, Bounds bounds) {
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        var random = new Random((bounds == Bounds.CYCLIC ? 17117 : 117) + face);
        for (int r = 0; r < n; r++) {
            var terms = new TreeMap<Integer, BigInteger>();
            for (int i = 0; i < n; i++) {
                int a = random.nextInt(11) - 5;
                if (a != 0) terms.put(i, BigInteger.valueOf(a));
            }
            int rhs = bounds == Bounds.CYCLIC ? 2 + (step + r) % 13 : 10 + random.nextInt(20);
            if (bounds == Bounds.PERTURBED && r == step % n) rhs++;
            rows.add(new ExactLinearProgram.Constraint(terms, BigInteger.valueOf(rhs)));
        }
        for (int i = 0; i < n; i++) {
            int rhs = bounds == Bounds.CYCLIC ? 1 + (step + i) % 7 : 20;
            rows.add(new ExactLinearProgram.Constraint(Map.of(i, BigInteger.ONE), BigInteger.valueOf(rhs)));
        }
        return rows;
    }

    private static BigInteger[] costs(int n, int seed) {
        var random = new Random(seed);
        var result = new BigInteger[n];
        for (int i = 0; i < n; i++) result[i] = BigInteger.valueOf(random.nextInt(21) - 10);
        return result;
    }

    static double objective(List<ExactLinearProgram.Constraint> rows, BigInteger[] costs,
                                    CountNumericRelaxation.Result result) {
        // These boxes all contain zero. Both cold and retained solves must produce a feasible point.
        if (result == null || result.phaseOneInfeasible() || result.point() == null) {
            throw new AssertionError("lost a bounded feasible relaxation");
        }
        var point = result.point();
        double value = 0;
        for (int i = 0; i < costs.length; i++) {
            if (!Double.isFinite(point[i]) || point[i] < -1e-6) throw new AssertionError("bad coordinate");
            value += costs[i].doubleValue() * point[i];
        }
        for (var row : rows) {
            double sum = 0, norm = 1 + Math.abs(row.upper().doubleValue());
            for (var term : row.terms().entrySet()) {
                double contribution = term.getValue().doubleValue() * point[term.getKey()];
                sum += contribution;
                norm += Math.abs(contribution);
            }
            if (sum > row.upper().doubleValue() + 1e-6 * norm) throw new AssertionError("row violated");
        }
        return value;
    }

    private static void alternating(Bounds bounds, int n, int seeds, int steps) {
        long coldWork = 0, warmWork = 0;
        for (int seed = 0; seed < seeds; seed++) {
            long memory = (bounds == Bounds.CYCLIC ? 128 : 256) << 20;
            var budget = budget(memory);
            var reference = budget(memory);
            try (var session = new CountNumericRelaxation.Session()) {
                var cost = costs(n, seed);
                for (int step = 0; step < steps; step++) {
                    var rows = rows(n, step % 2, step, bounds);
                    var cold = CountNumericRelaxation.solve(n, rows, cost, reference);
                    var warm = session.solve(n, rows, cost, budget);
                    double c = objective(rows, cost, cold), w = objective(rows, cost, warm);
                    if (Math.abs(c - w) > 1e-6 * (1 + Math.abs(c) + Math.abs(w))) {
                        throw new AssertionError(bounds + " n=" + n + " seed=" + seed + " step=" + step);
                    }
                }
            }
            if (budget.reservedBytes() != 0 || reference.reservedBytes() != 0) throw new AssertionError("leak");
            coldWork += reference.searchWork();
            warmWork += budget.searchWork();
        }
        System.out.println(bounds + " n=" + n + " calls=" + steps * seeds +
                " coldWork=" + coldWork + " warmWork=" + warmWork);
    }

    private static void lifecycle() {
        for (long memory : new long[]{1, 1024, 4096, 16384, 65536, 1L << 20}) {
            var budget = budget(memory);
            try (var session = new CountNumericRelaxation.Session()) {
                for (int step = 0; step < 30; step++) {
                    var rows = rows(4, step % 3, step, Bounds.CYCLIC);
                    var cost = costs(4, step % 4);
                    var result = session.solve(4, rows, cost, budget);
                    if (result != null) objective(rows, cost, result);
                    if (budget.reservedBytes() < 0 || budget.reservedBytes() > memory) {
                        throw new AssertionError("memory cap");
                    }
                }
            }
            if (budget.reservedBytes() != 0) throw new AssertionError("low memory leak");
        }
        var first = budget(128L << 20);
        var second = budget(128L << 20);
        var cancelled = new AtomicBoolean();
        var stopping = new PlanningBudget(0, 1_000_000, 128L << 20, cancelled::get, () -> 0L);
        var cost = costs(8, 2);
        try (var session = new CountNumericRelaxation.Session()) {
            for (int step = 0; step < 20; step++) {
                var rows = rows(8, step % 3, step, Bounds.CYCLIC);
                objective(rows, cost, session.solve(8, rows, cost, first));
            }
            var rows = rows(8, 0, 0, Bounds.CYCLIC);
            objective(rows, cost, session.solve(8, rows, cost, second));
            if (first.reservedBytes() != 0) throw new AssertionError("old request retained");
            objective(rows, cost, session.solve(8, rows, cost, stopping));
            if (second.reservedBytes() != 0) throw new AssertionError("second request retained");
            session.solve(8, rows(8, 1, 0, Bounds.CYCLIC), cost, stopping);
            cancelled.set(true);
            try {
                session.solve(8, rows(8, 0, 1, Bounds.CYCLIC), cost, stopping);
                throw new AssertionError("missed cancellation");
            } catch (CancellationException expected) {
                if (stopping.reservedBytes() != 0) throw new AssertionError("cancel leak");
            }
        }
    }

    public static void main(String[] args) {
        for (int n : new int[]{2, 4, 8, 16, 32}) alternating(Bounds.CYCLIC, n, 12, 100);
        for (var bounds : List.of(Bounds.STABLE, Bounds.PERTURBED)) {
            for (int n : new int[]{8, 32, 64}) alternating(bounds, n, 5, 60);
        }
        lifecycle();
    }
}
