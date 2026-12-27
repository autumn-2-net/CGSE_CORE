// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;

import static java.math.BigInteger.*;
import static org.cgse.core.ExactLinearProgram.Constraint;
import static org.cgse.core.ExactLinearProgram.Result.*;

/** A borrowed basis may be paused before its compatibility check or copy finishes. */
public final class CountSparseResumeTest {
    private static final int N = 128;
    private static final long GRANT = 100_000;

    private static List<Constraint> cycle(BigInteger upper) {
        var rows = new ArrayList<Constraint>();
        for (int j = 0; j < N; j++) rows.add(new Constraint(Map.of(j, ONE, (j + 1) % N, ONE),
                j == 0 ? upper : ONE));
        return List.copyOf(rows);
    }

    private static long child(PlanningBudget budget, CountSparseRelaxation.Snapshot parent,
                              List<Constraint> rows, BigInteger[] cost, long grant, int q) {
        long start = budget.searchWork(), held = budget.reservedBytes();
        try (var s = new CountSparseRelaxation(parent, true)) {
            CountNumericRelaxation.Result answer;
            do {
                long before = budget.searchWork();
                answer = s.solve(N, rows, cost, budget, grant - (before - start), q);
                long step = budget.searchWork() - before;
                // No pivots. Adding the single border can finish a slack operation.
                require(step <= q + 1L && budget.searchWork() - start <= grant);
                if (s.pending()) require(step > 0 && answer == null && s.snapshot() == null);
            } while (s.pending());
            long spent = budget.searchWork() - start;
            if (answer == null) return -spent;
            require(s.warm());
            var replay = ExactBasisCheck.replay(rows, cost, answer, budget, GRANT);
            require(replay.status() == OPTIMAL);
            for (var x : replay.point()) require(x.signum() == 0);
            return spent;
        } finally {
            require(budget.reservedBytes() == held);
        }
    }

    private static void interrupt(PlanningBudget b, CountSparseRelaxation.Snapshot snapshot, BigInteger[] cost,
                                  AtomicBoolean cancelled, int pause, boolean replace) {
        long held = b.reservedBytes();
        try (var s = new CountSparseRelaxation(snapshot, true)) {
            var old = cycle(TWO);
            for (int i = 0; i < pause; i++) {
                require(s.solve(N, old, cost, b, GRANT, 1) == null && s.pending() && s.snapshot() == null);
            }
            if (replace) {
                var fresh = cycle(ONE.negate());
                var hint = s.solve(N, fresh, cost, b, GRANT, GRANT);
                require(hint != null && !s.pending());
                var proof = ExactBasisCheck.replay(fresh, cost, hint, b, GRANT);
                require(proof.status() == INFEASIBLE);
            } else {
                cancelled.set(true);
                try {
                    s.solve(N, old, cost, b, GRANT, 1);
                    throw new AssertionError("ignored cancellation");
                } catch (CancellationException expected) {
                    require(!s.pending() && s.snapshot() == null && b.reservedBytes() == held);
                } finally {
                    cancelled.set(false);
                }
            }
        }
        require(b.reservedBytes() == held);
    }

    public static void main(String[] args) {
        var cancelled = new AtomicBoolean();
        var budget = new PlanningBudget(0, 1_000_000, 64L << 20, cancelled::get, System::nanoTime);
        var cost = new BigInteger[N];
        Arrays.fill(cost, ZERO);
        var model = cycle(ONE);
        var appended = new ArrayList<>(cycle(TWO));
        appended.add(new Constraint(Map.of(0, ONE), TWO));
        try (var parent = new CountSparseRelaxation(true)) {
            require(parent.solve(N, model, cost, budget, GRANT, GRANT) != null);
            try (var saved = parent.snapshot()) {
                require(saved != null);
                for (var rows : List.of(model, cycle(TWO), List.copyOf(appended))) {
                    long once = child(budget, saved, rows, cost, GRANT, 4096);
                    require(once > 0);
                    for (int q : new int[]{1, 3, 17}) {
                        require(child(budget, saved, rows, cost, once, q) == once);
                        require(child(budget, saved, rows, cost, once - 1, q) <= 0);
                    }
                }
                for (int pause : new int[]{1, 16, 48, 95}) {
                    interrupt(budget, saved, cost, cancelled, pause, true);
                    interrupt(budget, saved, cost, cancelled, pause, false);
                }
            }
        }
        require(budget.reservedBytes() == 0);
        System.out.println("Warm sparse visits, exact grant, replacement and cancellation passed");
    }

    private static void require(boolean ok) {
        if (!ok) throw new AssertionError();
    }
}
