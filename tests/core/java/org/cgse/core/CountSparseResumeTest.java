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

    private static List<Constraint> cycle(BigInteger upper) {
        var rows = new ArrayList<Constraint>();
        for (int j = 0; j < N; j++) rows.add(new Constraint(Map.of(j, ONE, (j + 1) % N, ONE),
                j == 0 ? upper : ONE));
        return List.copyOf(rows);
    }

    private static long child(PlanningBudget budget, CountSparseRelaxation.Snapshot parent,
                              List<Constraint> rows, BigInteger[] cost, boolean sliced) {
        long start = budget.searchWork(), held = budget.reservedBytes();
        try (var s = new CountSparseRelaxation(parent, true)) {
            CountNumericRelaxation.Result answer;
            boolean sawLookup = false;
            do {
                long before = budget.serviceTicks(), search = budget.threadTicks();
                answer = sliced ? LpTurns.visit(budget, () -> s.solve(N, rows, cost, budget)) : s.solve(N, rows, cost, budget);
                if (s.pending()) {
                    require(budget.serviceTicks() > before && answer == null && s.snapshot() == null);
                    sawLookup |= budget.threadTicks() == search;
                }
            } while (s.pending());
            require(!sliced || sawLookup && budget.cacheAccessWork() > 0);
            long spent = budget.searchWork() - start;
            if (answer == null) return -spent;
            require(s.warm());
            var replay = LpTurns.replay(rows, cost, answer, budget);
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
                var x = LpTurns.visit(b, () -> s.solve(N, old, cost, b));
                require(x == null && s.pending() && s.snapshot() == null);
            }
            if (replace) {
                var fresh = cycle(ONE.negate());
                var hint = s.solve(N, fresh, cost, b);
                require(hint != null && !s.pending());
                var proof = LpTurns.replay(fresh, cost, hint, b);
                require(proof.status() == INFEASIBLE);
            } else {
                cancelled.set(true);
                try {
                    s.solve(N, old, cost, b);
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
            require(parent.solve(N, model, cost, budget) != null);
            try (var saved = parent.snapshot()) {
                require(saved != null);
                for (var rows : List.of(model, cycle(TWO), List.copyOf(appended))) {
                    long once = child(budget, saved, rows, cost, false);
                    require(once > 0 && child(budget, saved, rows, cost, true) == once);
                }
                for (int pause : new int[]{1, 2, 3, 4}) {
                    interrupt(budget, saved, cost, cancelled, pause, true);
                    interrupt(budget, saved, cost, cancelled, pause, false);
                }
            }
        }
        require(budget.reservedBytes() == 0);
        System.out.println("Warm sparse visits, equal measured work, replacement and cancellation passed");
    }

    private static void require(boolean ok) {
        if (!ok) throw new AssertionError();
    }
}
