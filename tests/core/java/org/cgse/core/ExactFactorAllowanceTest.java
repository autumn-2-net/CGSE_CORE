// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;

import static java.math.BigInteger.ONE;

/** Exact sparse work is local to the grant, including unsuccessful attempts. */
public final class ExactFactorAllowanceTest {
    public static void main(String[] args) {
        direct();
        // Diagonal x_i <= 1, x >= 0, maximize sum(x_i). All ones is the unique optimum.
        revised(512, 2_048, true);
        // Replay the grants where the first refactor follows a nearly spent visit.
        revised(720, 104_804, false);
        revised(1_024, 145_554, false);
        revised(96, 750_000, false);
    }

    private static void direct() {
        var columns = new ArrayList<Map<Integer, ExactRational>>();
        for (int i = 0; i < 12; i++) columns.add(Map.of(i, ExactRational.ONE));
        var reference = new PlanningBudget(0, 10_000, () -> false);
        try (var full = ExactSparseFactor.build(columns, reference, 10_000)) {
            if (full == null) throw new AssertionError("identity factor");
        }
        long required = reference.searchWork();
        if (required == 0 || reference.reservedBytes() != 0) throw new AssertionError("reference");
        for (long left : new long[]{0, 1, required - 1, required, required + 1}) {
            var budget = new PlanningBudget(0, 10_000, () -> false);
            try (var factor = ExactSparseFactor.build(columns, budget, left)) {
                if ((factor != null) != (left >= required) || budget.searchWork() > left)
                    throw new AssertionError("factor grant " + left + ", spent " + budget.searchWork());
            }
            if (budget.reservedBytes() != 0) throw new AssertionError("partial factor");
        }
        var cancelled = new PlanningBudget(0, 10_000, () -> false);
        cancelled.cancel();
        try (var ignored = ExactSparseFactor.build(columns, cancelled, 0)) {
            throw new AssertionError("lost cancellation");
        } catch (CancellationException expected) {
            if (cancelled.reservedBytes() != 0) throw new AssertionError("cancelled factor");
        }
    }

    private static void revised(int n, long grant, boolean reconstruct) {
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        var cost = new BigInteger[n];
        var basis = new int[n];
        for (int i = 0; i < n; i++) {
            rows.add(new ExactLinearProgram.Constraint(Map.of(i, ONE), ONE));
            cost[i] = ONE;
            basis[i] = i;
        }
        var budget = new PlanningBudget(0, 4 * grant, 32L << 20, () -> false, System::nanoTime);
        try (var lp = new ExactRevisedProgram(n, rows, cost, budget)) {
            if (reconstruct) lp.reconstruct(basis);
            while (!lp.step()) {}
            if (budget.searchWork() > grant)
                throw new AssertionError("revised grant " + grant + ", spent " + budget.searchWork());
            if (lp.result() == ExactLinearProgram.Result.OPTIMAL) {
                for (var x : lp.point()) if (!ExactRational.ONE.equals(x)) throw new AssertionError("point");
            } else if (lp.result() != ExactLinearProgram.Result.UNKNOWN || lp.certificate() != null ||
                    lp.point() != null || grant == 750_000) throw new AssertionError("verdict " + lp.result());
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("revised workspace");
    }
}
