// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import static java.math.BigInteger.*;
import static org.cgse.core.ExactLinearProgram.Constraint;
import static org.cgse.core.ExactLinearProgram.Result.*;

/** A paused immutable sparse model keeps the unspent part of its last paid unit. */
public final class SparseVisitBudgetTest {
    private static List<Constraint> rows(int n, int width, boolean impossible) {
        var rows = new ArrayList<Constraint>();
        for (int i = 0; i < n; i++) {
            var a = new TreeMap<Integer, BigInteger>();
            for (int j = 0; j < width; j++) a.put((i + j) % n, i == (i + j) % n ? TWO : ONE);
            rows.add(new Constraint(a, impossible && i == 0 ? ONE.negate() : ONE));
        }
        return List.copyOf(rows);
    }

    private static long solve(int n, int width, boolean impossible, long grant, int q) {
        var rows = rows(n, width, impossible);
        var cost = new BigInteger[n];
        Arrays.fill(cost, width == 1 ? ONE.negate() : ONE);
        var b = new PlanningBudget(0, 100_000, () -> false);
        try (var s = new CountSparseRelaxation(true)) {
            CountNumericRelaxation.Result hint;
            do {
                long before = b.searchWork();
                hint = s.solve(n, rows, cost, b, grant - before, q);
                require(b.searchWork() <= grant, "exceeded grant");
                if (s.pending()) require(hint == null && s.snapshot() == null && b.searchWork() > before,
                        "premature export or stalled");
            } while (s.pending());
            long spent = b.searchWork();
            if (hint == null) return -spent;
            var checked = ExactBasisCheck.replay(rows, cost, hint, b, 50_000);
            require(checked.status() == (impossible ? INFEASIBLE : OPTIMAL), "invalid proposal");
            return spent;
        } finally {
            require(b.reservedBytes() == 0, "retained workspace");
        }
    }

    private static void replacePending() {
        int n = 47;
        var positive = rows(n, 3, false);
        var negative = rows(n, 3, true);
        var cost = new BigInteger[n];
        Arrays.fill(cost, ZERO);
        var b = new PlanningBudget(0, 100_000, () -> false);
        try (var s = new CountSparseRelaxation(true)) {
            require(s.solve(n, positive, cost, b, 10_000, 1) == null && s.pending(), "expected pending setup");
            var answer = s.solve(n, negative, cost, b, 10_000, 10_000);
            require(answer != null && answer.phaseOneInfeasible(), "old rows escaped");
            require(ExactBasisCheck.replay(negative, cost, answer, b, 10_000).status() == INFEASIBLE, "invalid ray");
        }
        require(b.reservedBytes() == 0, "replaced workspace leaked");
    }

    private static void require(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    public static void main(String[] args) {
        for (int n : new int[]{1, 11, 29}) for (boolean bad : new boolean[]{false, true}) {
            int width = Math.min(n, 3);
            long once = solve(n, width, bad, 10_000, 10_000);
            require(once > 0, "fixture not solved");
            for (int q : new int[]{1, 3, 17, 4096}) {
                require(solve(n, width, bad, once, q) == once, "rounded up per visit");
                require(solve(n, width, bad, once - 1, q) <= 0, "unpaid work");
            }
        }
        replacePending();
        System.out.println("Exact sparse grant, last unit and model identity passed");
    }
}
