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

    private static long solve(int n, int width, boolean impossible, long work, boolean sliced) {
        var rows = rows(n, width, impossible);
        var cost = new BigInteger[n];
        Arrays.fill(cost, width == 1 ? ONE.negate() : ONE);
        var b = new PlanningBudget(0, Math.max(1, work), () -> false);
        if (work == 0) b.charge(1);
        try (var s = new CountSparseRelaxation(true)) {
            CountNumericRelaxation.Result hint;
            do {
                long before = b.searchWork();
                hint = sliced ? LpTurns.visit(b, () -> s.solve(n, rows, cost, b)) : s.solve(n, rows, cost, b);
                if (s.pending()) require(hint == null && s.snapshot() == null && b.searchWork() > before,
                        "premature export or stalled");
            } while (s.pending());
            long spent = b.searchWork();
            if (hint == null) return -spent;
            var replay = new PlanningBudget(0, 50_000, () -> false);
            var checked = LpTurns.replay(rows, cost, hint, replay);
            require(replay.reservedBytes() == 0, "replay leaked");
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
            require(LpTurns.visit(b, () -> s.solve(n, positive, cost, b)) == null && s.pending(), "expected pending setup");
            var answer = s.solve(n, negative, cost, b);
            require(answer != null && answer.phaseOneInfeasible(), "old rows escaped");
            require(LpTurns.replay(negative, cost, answer, b).status() == INFEASIBLE, "invalid ray");
        }
        require(b.reservedBytes() == 0, "replaced workspace leaked");
    }

    private static void require(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    public static void main(String[] args) {
        for (int n : new int[]{1, 11, 29}) for (boolean bad : new boolean[]{false, true}) {
            int width = Math.min(n, 3);
            long once = solve(n, width, bad, 10_000, false);
            require(once > 0, "fixture not solved");
            require(solve(n, width, bad, once, true) == once, "rounded up per visit");
            try {
                solve(n, width, bad, once - 1, true);
                throw new AssertionError("unpaid work");
            } catch (PlanningBudget.Exhausted exhausted) {
                require(exhausted.limit() == PlanningBudget.Limit.SEARCH_LIMIT, "wrong limit");
            }
        }
        replacePending();
        System.out.println("Exact sparse work, last unit and model identity passed");
    }
}
