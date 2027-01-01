// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;

import static java.math.BigInteger.ONE;

/** Exact sparse factors share one account across handoffs and cancellation. */
public final class ExactFactorAllowanceTest {
    public static void main(String[] args) {
        direct();
        factorizations();
        revised(160, 20_000_000, false, false, true);
        // Diagonal x_i <= 1, x >= 0, maximize sum(x_i). All ones is the unique optimum.
        // The first case reconstructs an offered basis. The others require refactoring.
        long paid = revised(512, 2_000_000, true, false, true);
        revised(512, paid, true, true, true);
        revised(512, paid - 1, true, true, false);
        revised(720, 104_804, false, true, false);
        revised(1_024, 145_554, false, true, false);
        long ordinary = revised(96, 750_000, false, false, true);
        revised(96, ordinary, false, true, true);
        rejectedBasis();
        System.out.println("Exact factor paid=" + paid + " ordinary=" + ordinary);
    }

    private static void factor(List<Map<Integer, ExactRational>> columns, ExactRational[] rhs, int stop) {
        int[] calls = {0};
        var b = new PlanningBudget(0, 20_000_000, 256L << 20,
                () -> stop != 0 && ++calls[0] >= stop, System::nanoTime);
        try (var f = new ExactSparseFactor(columns, b)) {
            if (!f.advance(() -> { b.charge(1); return true; })) throw new AssertionError("unpaid pivot");
            if (!f.ready()) return;
            for (boolean transpose : List.of(false, true)) {
                var x = rhs.clone();
                if (transpose) f.transpose(x, () -> b.charge(1));
                else f.solve(x, () -> b.charge(1));
                var sums = new ExactRational[x.length];
                Arrays.fill(sums, ExactRational.ZERO);
                for (int j = 0; j < x.length; j++) for (var e : columns.get(j).entrySet()) {
                    int i = e.getKey();
                    int row = transpose ? j : i;
                    sums[row] = sums[row].add(e.getValue().multiply(x[transpose ? i : j]));
                }
                if (!Arrays.equals(sums, rhs)) throw new AssertionError("wrong sparse substitution");
            }
            solved++;
        } catch (CancellationException cancelled) {
            if (stop == 0) throw cancelled;
        } finally {
            if (b.reservedBytes() != 0) throw new AssertionError("sparse storage");
        }
    }

    private static int solved;

    private static void factorizations() {
        var rng = new Random(917227);
        for (int sample = 0; sample < 1000; sample++) {
            int n = 2 + rng.nextInt(18);
            var columns = new ArrayList<Map<Integer, ExactRational>>();
            var rhs = new ExactRational[n];
            for (int j = 0; j < n; j++) {
                var column = new TreeMap<Integer, ExactRational>();
                for (int i = 0; i < n; i++) if (rng.nextInt(4) == 0 || i == j)
                    column.put(i, ExactRational.of(BigInteger.valueOf(rng.nextInt(19) - 9)));
                columns.add(column);
                rhs[j] = ExactRational.of(BigInteger.valueOf(rng.nextInt(19) - 9));
            }
            factor(columns, rhs, 0);
        }
        if (solved == 0) throw new AssertionError("no factors checked");
        System.out.println("sparse matrices=1000 solved=" + solved);
        var columns = List.of(Map.of(0, ExactRational.ONE, 1, ExactRational.ONE),
                Map.of(0, ExactRational.ONE, 1, ExactRational.of(BigInteger.TWO)));
        for (int stop = 1; stop < 256; stop++)
            factor(columns, new ExactRational[]{ExactRational.ONE, ExactRational.ZERO}, stop);
    }

    private static void direct() {
        var columns = new ArrayList<Map<Integer, ExactRational>>();
        for (int i = 0; i < 12; i++) columns.add(Map.of(i, ExactRational.ONE));
        var reference = new PlanningBudget(0, 10_000, () -> false);
        try (var full = new ExactSparseFactor(columns, reference)) {
            if (!full.advance(() -> { reference.charge(1); return true; }) || !full.ready())
                throw new AssertionError("identity factor");
        }
        long required = reference.searchWork();
        if (required <= 1 || reference.reservedBytes() != 0) throw new AssertionError("reference");
        for (long cap : new long[]{1, required - 1, required, required + 1}) {
            var budget = new PlanningBudget(0, cap, () -> false);
            try (var factor = new ExactSparseFactor(columns, budget)) {
                try {
                    factor.advance(() -> { budget.charge(1); return true; });
                    if (cap < required || !factor.ready()) throw new AssertionError("missing interruption");
                } catch (PlanningBudget.Exhausted stop) {
                    if (stop.limit() != PlanningStatus.Stop.SEARCH_LIMIT || cap >= required || factor.ready()) throw stop;
                }
            }
            if (budget.reservedBytes() != 0) throw new AssertionError("partial factor");
        }
        var cancel = new PlanningBudget(0, 10_000, () -> false);
        try (var factor = new ExactSparseFactor(columns, cancel)) {
            boolean paused = !factor.advance(() -> {
                if (cancel.searchWork() > 0) return false;
                cancel.charge(1);
                return true;
            });
            if (!paused || factor.ready()) throw new AssertionError("premature publication");
            cancel.cancel();
            try {
                factor.advance(() -> { cancel.charge(1); return true; });
                throw new AssertionError("lost cancellation");
            } catch (CancellationException expected) {
                if (cancel.reservedBytes() != 0 || factor.ready()) throw new AssertionError("cancelled factor");
            }
        }
    }

    private static long revised(int n, long cap, boolean reconstruct, boolean sliced, boolean enough) {
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        var cost = new BigInteger[n];
        var basis = new int[n];
        for (int i = 0; i < n; i++) {
            rows.add(new ExactLinearProgram.Constraint(Map.of(i, ONE), ONE));
            cost[i] = ONE;
            basis[i] = i;
        }
        var budget = new PlanningBudget(0, cap, 32L << 20, () -> false, System::nanoTime);
        try (var lp = new ExactRevisedProgram(n, rows, cost, budget)) {
            if (reconstruct && !lp.reconstruct(basis)) throw new AssertionError("missing basis");
            try {
                while (!(sliced ? LpTurns.visit(budget, lp::step) : lp.step())) {
                    if (lp.point() != null || lp.certificate() != null) throw new AssertionError("partial verdict");
                }
                if (!enough || lp.result() != ExactLinearProgram.Result.OPTIMAL) throw new AssertionError("verdict");
                for (var x : lp.point()) if (!ExactRational.ONE.equals(x)) throw new AssertionError("point");
                for (var p : lp.optimumDual()) if (!ExactRational.ONE.equals(p)) throw new AssertionError("dual");
            } catch (PlanningBudget.Exhausted stop) {
                if (enough || stop.limit() != PlanningStatus.Stop.SEARCH_LIMIT || lp.result() != null) throw stop;
            }
            return budget.searchWork();
        } finally {
            if (budget.reservedBytes() != 0) throw new AssertionError("revised workspace");
        }
    }

    private static void rejectedBasis() {
        var rows = List.of(new ExactLinearProgram.Constraint(Map.of(0, ONE), ONE),
                new ExactLinearProgram.Constraint(Map.of(1, ONE), ONE));
        var budget = new PlanningBudget(0, 4096, () -> false);
        try (var lp = new ExactRevisedProgram(2, rows, new BigInteger[]{ONE, ONE}, budget)) {
            if (!lp.reconstruct(new int[]{0, 0})) throw new AssertionError("missing proposal");
            while (!LpTurns.visit(budget, lp::step)) {}
            if (!lp.proposalRejected() || lp.result() != ExactLinearProgram.Result.UNKNOWN ||
                    lp.point() != null || lp.certificate() != null) throw new AssertionError("singular proposal accepted");
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("rejected basis leak");
    }
}
