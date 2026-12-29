// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

import static java.math.BigInteger.*;
import static org.cgse.core.ExactLinearProgram.Constraint;

/** Ordered LP proposals borrow a single immutable set of constraints. */
public final class CountSparseProjectionTest {
    public static void main(String[] args) throws Exception {
        for (boolean wide : new boolean[]{false, true}) {
            large(1536, wide);
            capped(444, wide, 8L << 20);
            capped(44, wide, 16L << 20);
        }
        continuation();
        System.out.println("Sparse demand projections: original rows, request limits, suspension and cancellation passed");
    }

    private static List<Constraint> system(int n, boolean coupled) {
        var rows = new ArrayList<Constraint>();
        for (int i = 0; i < n; i++) rows.add(new Constraint(Map.of(i, ONE), valueOf(2 + (i % 4))));
        for (int i = 0; i < n; i += 2) {
            int j = (i + 2) % n;
            if (coupled) {
                rows.add(new Constraint(Map.of(i, ONE.negate(), i + 1, ONE.negate(), j, ONE), ONE.negate()));
                rows.add(new Constraint(Map.of(i + 1, ONE.negate(), j, ONE.negate(), j + 1, ONE), ONE.negate()));
            } else {
                rows.add(new Constraint(Map.of(i, ONE.negate(), i + 1, ONE.negate()), TWO.negate()));
                rows.add(new Constraint(Map.of(i, ONE, j + 1, ONE), TWO));
            }
        }
        return List.copyOf(rows);
    }

    private static void verify(List<Constraint> rows, BigInteger[] point, int n) {
        check(point != null && point.length == n, "missing full vector");
        for (var x : point) check(x != null && x.signum() >= 0, "negative count");
        for (var row : rows) {
            var activity = ZERO;
            for (var t : row.terms().entrySet())
                activity = activity.add(t.getValue().multiply(point[t.getKey()]));
            check(activity.compareTo(row.upper()) <= 0, "original inequality violated");
        }
    }

    private static void large(int n, boolean wide) throws Exception {
        var rows = system(n, false);
        var witness = new BigInteger[n];
        Arrays.fill(witness, ONE);
        verify(rows, witness, n);
        // Enough for sparse operands and factors, too small for the dense rectangle.
        long grant = 262144, bytes = 24L << 20;
        check(CountNumericRelaxation.workspaceBytes(n, rows.size()) > bytes, "rectangle still fits");
        var budget = new PlanningBudget(0, 2 * grant, bytes, () -> false, System::nanoTime);
        var other = Executors.newSingleThreadExecutor();
        try (var owner = new CountDemandProjection(n, rows, budget, grant, 128, wide)) {
            for (int turn = 0; ; turn++) {
                check(turn <= grant, "no progress");
                boolean done = (turn % 23) == 0 ? other.submit(owner::step).get() : owner.step();
                if (done) break;
            }
            verify(rows, owner.result(), n);
            check(owner.work() == budget.searchWork() && owner.work() <= grant, "wrong local clock");
        } finally {
            other.shutdownNow();
        }
        check(budget.reservedBytes() == 0 && budget.peakBytes() <= bytes, "projection memory leaked");
    }

    private static void capped(int n, boolean wide, long bytes) {
        var rows = system(n, true);
        for (long grant : new long[]{1, 4095, 32768, 131072, 524288}) {
            var budget = new PlanningBudget(0, grant, bytes, () -> false, System::nanoTime);
            try (var owner = new CountDemandProjection(n, rows, budget, grant, 128, wide)) {
                while (!owner.step()) {}
                if (owner.result() != null) verify(rows, owner.result(), n);
            } catch (PlanningBudget.Exhausted stop) {
                if (stop.limit() != PlanningBudget.Limit.SEARCH_LIMIT) throw stop;
            }
            check(budget.reservedBytes() == 0, "interrupted projection leaked");
        }
    }

    private static void continuation() {
        int n = 3072;
        var rows = system(n, false);
        var c = new BigInteger[n];
        Arrays.fill(c, ONE.negate());
        long entries = rows.stream().mapToLong(r -> r.terms().size()).sum();
        var stop = new AtomicBoolean();
        for (long bytes : new long[]{4096L, 4L << 20}) {
            var b = new PlanningBudget(0, 65536, bytes, stop::get, System::nanoTime);
            stop.set(false);
            try (var p = new CountNumericRelaxation.Projection(b, true)) {
                var first = LpTurns.visit(b, () -> p.solve(rows, c, entries));
                check(first == null, "expected a refusal or suspension");
                if (bytes < 1L << 20) {
                    if (p.pending()) check(p.solve(rows, c, entries) == null, "missing memory");
                    check(!p.pending(), "memory refusal must not wait forever");
                } else {
                    check(p.pending(), "discarded a paid slice");
                    stop.set(true);
                    try {
                        p.solve(rows, c, entries);
                        throw new AssertionError("ignored cancellation");
                    } catch (CancellationException expected) {
                        // Cancel while this projection still owns its matrix.
                    }
                }
            }
            check(b.reservedBytes() == 0 && b.searchWork() <= 32768, "cancelled projection retained memory");
        }
    }

    private static void check(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }
}
