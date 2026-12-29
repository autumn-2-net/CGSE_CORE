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

    private static void direct() {
        var columns = new ArrayList<Map<Integer, ExactRational>>();
        for (int i = 0; i < 12; i++) columns.add(Map.of(i, ExactRational.ONE));
        var reference = new PlanningBudget(0, 10_000, () -> false);
        try (var full = new ExactSparseFactor(columns, reference)) {
            if (!full.advance(() -> { reference.check(); return true; }) || !full.ready())
                throw new AssertionError("identity factor");
        }
        long required = reference.searchWork();
        if (required <= 1 || reference.reservedBytes() != 0) throw new AssertionError("reference");
        for (long cap : new long[]{1, required - 1, required, required + 1}) {
            var budget = new PlanningBudget(0, cap, () -> false);
            try (var factor = new ExactSparseFactor(columns, budget)) {
                try {
                    factor.advance(() -> { budget.check(); return true; });
                    if (cap < required || !factor.ready()) throw new AssertionError("missing interruption");
                } catch (PlanningBudget.Exhausted stop) {
                    if (stop.limit() != PlanningBudget.Limit.SEARCH_LIMIT || cap >= required || factor.ready()) throw stop;
                }
            }
            if (budget.reservedBytes() != 0) throw new AssertionError("partial factor");
        }
        var cancel = new PlanningBudget(0, 10_000, () -> false);
        try (var factor = new ExactSparseFactor(columns, cancel)) {
            boolean paused = !factor.advance(() -> {
                if (cancel.searchWork() > 0) return false;
                cancel.check();
                return true;
            });
            if (!paused || factor.ready()) throw new AssertionError("premature publication");
            cancel.cancel();
            try {
                factor.advance(() -> { cancel.check(); return true; });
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
                if (enough || stop.limit() != PlanningBudget.Limit.SEARCH_LIMIT || lp.result() != null) throw stop;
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
