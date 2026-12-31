// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;

import static java.math.BigInteger.*;
import static org.cgse.core.ExactLinearProgram.Constraint;

/** The parent remains funded in both arms. Only the child sees a different cache. */
public final class ExactParentBudgetTest {
    private record Cost(long paid, long access, long work) {}

    public static void main(String[] args) {
        preserveParkedFrontier();
        collisionsAndOrder();
        for (boolean direct : new boolean[]{false, true}) {
            var cold = revised(direct, false, true, false, 1_000_000);
            var miss = revised(direct, true, true, false, cold.work());
            if (miss.paid() != cold.paid() || miss.access() <= cold.access())
                throw new AssertionError("late revised miss charged to solver " + miss + " / " + cold);
            revised(direct, true, false, false, 1_000_000);
            revised(direct, true, false, true, 1_000_000);
        }
        for (boolean changed : new boolean[]{false, true}) {
            transfer(changed, false);
            transfer(changed, true);
        }
        for (int n : new int[]{4, 8, 16}) {
            var cold = missedExtension(n, false, 1_000_000);
            var miss = missedExtension(n, true, cold.work());
            if (cold.paid() <= 0 || cold.paid() != miss.paid() || miss.access() <= cold.access())
                throw new AssertionError("unaffordable parent cost " + cold + " / " + miss);
        }
    }

    private static Cost revised(boolean direct, boolean offered, boolean miss, boolean cancel, long work) {
        int n = 16;
        var stop = new AtomicBoolean();
        var b = new PlanningBudget(0, work, 1_000_000, 0, 4L << 20, stop::get, System::nanoTime);
        var original = new ArrayList<Constraint>();
        var current = new ArrayList<Constraint>();
        var indices = new int[n];
        var cost = new BigInteger[n];
        Arrays.fill(cost, ONE);
        for (int i = 0; i < n; i++) {
            indices[i] = i;
            original.add(new Constraint(Map.of(i, ONE), TEN));
            current.add(new Constraint(Map.of(i, miss && i == n - 1 ? TWO : ONE), i == n - 1 ? TWO : TEN));
        }
        long start = b.threadTicks(), served = b.serviceTicks();
        long bytes = 256L + 96L * n;
        b.reserve(bytes);
        ExactLinearProgram outer;
        ExactRevisedProgram inner;
        try (var basis = new ExactLinearProgram.Basis(n, List.copyOf(original), cost, indices, b, bytes)) {
            var prior = offered ? basis : null;
            outer = direct ? null : new ExactLinearProgram(n, current, cost, b, prior, true);
            inner = direct ? new ExactRevisedProgram(n, current, cost, b, prior) : null;
        }
        try (outer; inner) {
            if (offered) {
                current.clear();
                cost[n - 1] = ZERO;
            }
            if (b.serviceTicks() - served - (b.threadTicks() - start) > PlanningBudget.WORK_SCALE)
                throw new AssertionError("synchronous revised parent read");
            boolean done;
            do {
                long search = b.threadTicks(), service = b.serviceTicks();
                done = CountFrontierChecks.visit(b, 1, direct ? inner::step : outer::step);
                long access = b.serviceTicks() - service - (b.threadTicks() - search);
                if (access > PlanningBudget.WORK_SCALE) throw new AssertionError("revised cache burst " + access);
                if (cancel && b.cacheAccessWork() > n / 2) {
                    stop.set(true);
                    try {
                        if (direct) inner.step();
                        else outer.step();
                        throw new AssertionError("ignored cancellation");
                    } catch (CancellationException expected) {
                        return null;
                    }
                }
            } while (!done);
            if (cancel || (direct ? inner.hot() : outer.hot()) != (offered && !miss) ||
                    (direct ? inner.result() : outer.result()) != ExactLinearProgram.Result.OPTIMAL ||
                    !(direct ? inner.point() : outer.point())[n - 1].equals(ExactRational.of(miss ? ONE : TWO)))
                throw new AssertionError("stale revised parent");
            long paid = b.threadTicks() - start;
            return new Cost(paid, b.serviceTicks() - served - paid, b.searchWork());
        } finally {
            if (b.reservedBytes() != 0) throw new AssertionError("leaked revised parent");
        }
    }

    private static void collisionsAndOrder() {
        var b = new PlanningBudget(0, 100_000, 100_000, 0, 1L << 20, () -> false, System::nanoTime);
        // 2^32 and 31 have the same BigInteger hash. The older bound
        // strictly forbids the new optimum x = 1 even when y = 0.
        var old = new Constraint(Map.of(0, ONE.shiftLeft(32), 1, ONE), valueOf(31));
        var changed = new Constraint(Map.of(0, valueOf(31), 1, ONE), valueOf(31));
        var upper = new Constraint(Map.of(1, ONE), TWO);
        var cost = new BigInteger[]{ONE, ZERO};
        if (old.hashCode() != changed.hashCode()) throw new AssertionError("expected colliding rows");
        try (var parent = new ExactLinearProgram(2, List.of(old, upper), cost, b, null, true)) {
            while (!parent.step()) {}
            try (var basis = parent.takeBasis();
                 var child = new ExactLinearProgram(2, List.of(changed, upper), cost, b, basis, true)) {
                CountFrontierChecks.finish(b, 1, child::step);
                if (child.hot() || child.result() != ExactLinearProgram.Result.OPTIMAL ||
                        !child.point()[0].equals(ExactRational.ONE))
                    throw new AssertionError("inherited a colliding constraint");
            }
        }
        var x = new Constraint(Map.of(0, ONE), TEN);
        cost[1] = TWO;
        try (var parent = new ExactLinearProgram(2, List.of(x, upper), cost, b, null, true)) {
            while (!parent.step()) {}
            try (var basis = parent.takeBasis();
                 var child = new ExactLinearProgram(2, List.of(upper, x, x), cost, b, basis, true)) {
                CountFrontierChecks.finish(b, 1, child::step);
                var expected = new ExactRational[]{ExactRational.of(TWO), ExactRational.ONE, ExactRational.ZERO};
                if (!child.hot() || !Arrays.equals(child.optimumDual(), expected))
                    throw new AssertionError("dual did not follow input order");
            }
        }
        if (b.reservedBytes() != 0) throw new AssertionError("leaked parent index");
    }

    private static void transfer(boolean changed, boolean cancel) {
        int n = 8;
        long table = ExactLinearProgram.denseBytes(n, n);
        long childTable = ExactLinearProgram.denseBytes(n, n + 1);
        var cancelled = new AtomicBoolean();
        var b = new PlanningBudget(0, 100_000, 100_000, 0, table + childTable, cancelled::get, System::nanoTime);
        var rows = new ArrayList<Constraint>();
        var cost = new BigInteger[n];
        Arrays.fill(cost, ONE);
        for (int i = 0; i < n; i++) rows.add(new Constraint(Map.of(i, ONE), TEN));
        ExactLinearProgram child;
        try (var solver = new ExactLinearProgram(n, rows, cost, b, null, true)) {
            while (!solver.step()) {}
            try (var basis = solver.takeBasis()) {
                if (changed) rows.set(n - 1, new Constraint(Map.of(n - 1, ONE), TWO));
                child = new ExactLinearProgram(n, rows, cost, b, basis, true);
            }
        }
        // Production releases its reference immediately after construction.
        // The suspended child must own everything it still reads.
        try (child) {
            rows.clear();
            cost[0] = ZERO;
            long paid = b.threadTicks(), access = 0;
            boolean done;
            do {
                long start = b.serviceTicks(), search = b.threadTicks();
                done = CountFrontierChecks.visit(b, 1, child::step);
                long scans = b.serviceTicks() - start - (b.threadTicks() - search);
                if (scans > PlanningBudget.WORK_SCALE) throw new AssertionError("unsliced read " + scans);
                access += scans;
                if (cancel && (!changed || b.reservedBytes() == table + childTable && scans != 0)) {
                    cancelled.set(true);
                    try {
                        child.step();
                        throw new AssertionError("ignored cancellation");
                    } catch (CancellationException expected) {
                        return;
                    }
                }
            } while (!done);
            if (cancel || !child.hot() || child.result() != ExactLinearProgram.Result.OPTIMAL ||
                    !child.point()[0].equals(ExactRational.of(TEN)) ||
                    !child.point()[n - 1].equals(ExactRational.of(changed ? TWO : TEN)) || b.threadTicks() == paid)
                throw new AssertionError("stale point, lost basis or unpaid verification");
            if (changed && access < (long) (n + 2) * n * PlanningBudget.Operation.SCAN.ticks)
                throw new AssertionError("missing table transfer");
            try (var saved = child.takeBasis()) {
                if (saved == null || b.reservedBytes() != (changed ? childTable : table) ||
                        !changed && b.peakBytes() >= table * 2)
                    throw new AssertionError("duplicated or unfunded basis");
            }
        } finally {
            if (b.reservedBytes() != 0) throw new AssertionError("leaked handoff");
        }
    }

    private static void preserveParkedFrontier() {
        var rows = List.of(new Constraint(Map.of(0, ONE), TWO));
        long table = ExactLinearProgram.denseBytes(1, 1);
        var b = new PlanningBudget(0, 10_000, table + 768, () -> false, System::nanoTime);
        b.reserve(768);
        var prior = b.parked(shortage -> {
            throw new AssertionError("optional factor requested " + shortage + " parked bytes");
        });
        try (var lp = new ExactLinearProgram(1, rows, new BigInteger[]{ONE}, b)) {
            while (!lp.step()) {}
            if (lp.result() != ExactLinearProgram.Result.OPTIMAL || !lp.point()[0].equals(ExactRational.of(TWO)))
                throw new AssertionError("lost uncached optimum");
        } finally {
            b.parked(prior);
            b.release(768);
        }
        if (b.reservedBytes() != 0) throw new AssertionError("leaked pivot factor");
    }

    private static Cost missedExtension(int n, boolean offered, long work) {
        long bytes = 2 * ExactLinearProgram.denseBytes(n, n);
        var b = new PlanningBudget(0, work, 1_000_000, 0, bytes, () -> false, System::nanoTime);
        var rows = new ArrayList<Constraint>();
        for (int i = 0; i < n; i++) rows.add(new Constraint(Map.of(i, ONE), TEN));
        var cost = new BigInteger[n];
        Arrays.fill(cost, ONE);
        try (var parent = new ExactLinearProgram(n, rows, cost, b, null, true)) {
            while (!parent.step()) {}
            try (var basis = parent.takeBasis()) {
                if (basis == null || basis.table == null) throw new AssertionError("no dense basis");
                // The tighter last row implies the old one. The augmented table
                // would exceed the cap by one row. A cold table fits exactly.
                rows.set(n - 1, new Constraint(Map.of(n - 1, ONE), TWO));
                long start = b.threadTicks(), served = b.serviceTicks();
                try (var child = new ExactLinearProgram(n, rows, cost, b, offered ? basis : null, true)) {
                    CountFrontierChecks.finish(b, 1, child::step);
                    if (child.hot() || child.result() != ExactLinearProgram.Result.OPTIMAL ||
                            !child.point()[n - 1].equals(ExactRational.of(TWO)) || b.cachePreparationWork() != 0)
                        throw new AssertionError("failed child or stale parent");
                    long paid = b.threadTicks() - start;
                    return new Cost(paid, b.serviceTicks() - served - paid, b.searchWork());
                }
            }
        } finally {
            if (b.reservedBytes() != 0) throw new AssertionError("leaked parent or scratch");
        }
    }
}
