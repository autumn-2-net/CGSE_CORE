// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import static java.math.BigInteger.*;
import static org.cgse.core.ExactLinearProgram.Constraint;

/** Numerical proposals retain full rows and remain subject to original-domain checks. */
public final class CountLpCapacityTest {
    public static void main(String[] args) {
        shape();
        boundaryChange();
        for (boolean reverse : new boolean[]{false, true}) {
            chain(reverse);
            lastRow(reverse);
        }
        sparse();
        sparseStops();
        weighted();
    }

    private static Constraint row(int n, BigInteger coefficient, BigInteger upper) {
        var terms = new TreeMap<Integer, BigInteger>();
        for (int i = 0; i < n; i++) terms.put(i, coefficient);
        return new Constraint(terms, upper);
    }

    private static BigInteger[] fill(int n, BigInteger value) {
        var array = new BigInteger[n];
        Arrays.fill(array, value);
        return array;
    }

    private static PlanningBudget budget(long bytes) {
        return new PlanningBudget(0, 8_000_000, bytes, () -> false, () -> 0);
    }

    private static void shape() {
        int n = 133;
        var b = budget(16L << 20);
        var rows = List.of(row(n, TWO.negate(), TWO.negate()));
        var lo = fill(n, ZERO);
        var hi = fill(n, TWO);
        check(CountIntegerLpLearning.support(rows, lo, hi, b) == 0, "Skipped complete wide row");
        try (var session = new CountIntegerLpLearning();
             var result = session.solve(rows, lo, hi, 0, b)) {
            check(result != null && result.point != null && Arrays.stream(result.point).allMatch(Double::isFinite),
                    "Partial wide projection");
            check(Arrays.stream(result.point).sum() >= 1 - 1e-7, "Violated full wide row");
        }
        check(b.reservedBytes() == 0, "Leaked wide support");
    }

    private static void boundaryChange() {
        var rows = new ArrayList<Constraint>();
        rows.add(new Constraint(Map.of(0, TWO, 1, valueOf(3)), valueOf(12)));
        rows.add(new Constraint(Map.of(0, TWO.negate(), 1, valueOf(-3)), valueOf(-6)));
        rows.add(new Constraint(Map.of(0, ONE, 2, ONE.negate()), ONE.negate()));
        var lo = fill(3, ZERO);
        var hi = new BigInteger[]{TEN, TEN, null};
        var b = budget(16L << 20);
        try (var session = new CountIntegerLpLearning()) {
            try (var initial = session.solve(rows, lo, hi, 0, b)) {
                check(initial != null && Double.isNaN(initial.point[2]), "Unbounded side assigned");
            }
            hi[2] = TEN;
            try (var expanded = session.solve(rows, lo, hi, 0, b)) {
                check(expanded != null && expanded.point[2] >= expanded.point[0] + 1 - 1e-7,
                        "Newly finite boundary row missing");
            }
            rows.set(2, new Constraint(Map.of(2, ONE.negate()), ONE.negate()));
            try (var detached = session.solve(rows, lo, hi, 0, b)) {
                check(detached != null && Double.isNaN(detached.point[2]), "Retained a disconnected row");
            }
            rows.set(2, new Constraint(Map.of(1, ONE, 2, ONE.negate()), ONE.negate()));
            try (var linked = session.solve(rows, lo, hi, 0, b)) {
                check(linked != null && linked.point[2] >= linked.point[1] + 1 - 1e-7, "Stale row ownership");
            }
        }
        check(b.reservedBytes() == 0, "Boundary support leaked");
    }

    private static void chain(boolean reverse) {
        int n = 152;
        var rows = new ArrayList<Constraint>();
        // The first weighted choice connects transitively to every bounded
        // column, including the far end of the backward encounter order.
        rows.add(new Constraint(Map.of(0, TWO.negate(), 1, valueOf(-3)), TWO.negate()));
        for (int i = 1; i < n - 2; i++) rows.add(new Constraint(Map.of(i, ONE, i + 1, ONE.negate()), ZERO));
        if (reverse) Collections.reverse(rows.subList(1, rows.size()));
        rows.add(new Constraint(Map.of(0, ONE, n - 1, ONE.negate()), ONE.negate()));
        var lo = fill(n, ZERO);
        var hi = fill(n, TWO);
        hi[n - 1] = null;
        var b = budget(16L << 20);
        try (var session = new CountIntegerLpLearning();
             var result = session.solve(rows, lo, hi, 0, b)) {
            check(result != null && result.point != null, "No finite support");
            for (int i = 0; i < n - 1; i++) check(Double.isFinite(result.point[i]), "Lost a reachable coordinate");
            check(Double.isNaN(result.point[n - 1]) && result.integerPoint[n - 1] == null,
                    "Invented an unbounded coordinate");
            // Completing the omitted coordinate by zero violates the last row.
            check(!result.numericalInfeasible && result.point[0] >= 0, "Partial projection refuted the model");
        }
        check(b.reservedBytes() == 0, "Leaked chain");
    }

    private static void lastRow(boolean reverse) {
        int n = 9;
        var rows = new ArrayList<Constraint>();
        for (int r = 0; r < 600; r++) rows.add(row(n, TWO, valueOf(40L + r)));
        rows.add(row(n, TWO.negate(), TWO.negate()));
        if (reverse) Collections.reverse(rows);
        var b = budget(16L << 20);
        try (var session = new CountIntegerLpLearning();
             var result = session.solve(rows, fill(n, ZERO), fill(n, TWO), 0, b)) {
            check(result != null && result.point != null && Arrays.stream(result.point).sum() >= 1 - 1e-7,
                    "Dropped the only nontrivial row");
        }
        check(b.reservedBytes() == 0, "Leaked late-row support");
    }

    private static void sparse() {
        int n = 700;
        var rows = List.of(row(n, TWO.negate(), TWO.negate()));
        var lo = fill(n, ZERO);
        var hi = fill(n, ONE);
        List<Double> reference = null;
        long ticks = 0, peak = 0;
        for (int ticket : new int[]{0, 1, 37}) {
            var b = budget(1L << 20);
            check(CountNumericRelaxation.workspaceBytes(n, n + 1) > b.memoryLimitBytes(), "Dense table would fit");
            try (var session = new CountLpLearning.Session(false)) {
                CountLpLearning.Result result;
                if (ticket == 0) result = session.solve(rows, lo, hi, b);
                else {
                    CountLpLearning.Result[] saved = new CountLpLearning.Result[1];
                    int turns = CountFrontierChecks.finish(b, ticket, () -> {
                        saved[0] = session.pending() ? session.resume() : session.solve(rows, lo, hi, b);
                        return !session.pending();
                    });
                    check(turns > 0, "No sparse yield");
                    result = saved[0];
                }
                try (result) {
                    check(result != null && result.point != null && Arrays.stream(result.point).sum() >= 1 - 1e-7,
                            "No sparse proposal");
                    var values = Arrays.stream(result.point).boxed().toList();
                    if (reference == null) reference = values;
                    else check(reference.equals(values), "Sparse point changed after a yield");
                }
            }
            check(b.reservedBytes() == 0, "Leaked sparse projection");
            if (ticket == 0) {
                ticks = b.searchTicks();
                peak = b.peakBytes();
            } else check(ticks == b.searchTicks() && peak == b.peakBytes(), "Repeated admission on sparse resume");
            System.out.println("columns=" + n + " ticket=" + ticket + " ticks=" + b.searchTicks() + " peak=" + b.peakBytes());
        }
    }

    private static void sparseStops() {
        int n = 700;
        var rows = List.of(row(n, TWO.negate(), TWO.negate()));
        var lo = fill(n, ZERO);
        var hi = fill(n, ONE);
        var stopped = new java.util.concurrent.atomic.AtomicBoolean();
        var b = new PlanningBudget(0, 8_000_000, 1L << 20, stopped::get, () -> 0);
        try (var session = new CountLpLearning.Session(false)) {
            CountFrontierChecks.visit(b, 1, () -> {
                try (var result = session.solve(rows, lo, hi, b)) {
                    check(result == null && session.pending(), "Expected suspended sparse relaxation");
                    return false;
                }
            });
            stopped.set(true);
            try (var unexpected = session.resume()) {
                throw new AssertionError("Ignored cancellation");
            } catch (java.util.concurrent.CancellationException expected) {
                check(!session.pending() && b.reservedBytes() == 0, "Retained cancelled workspace");
            }
        }
        var tight = budget(64L << 10);
        try (var session = new CountLpLearning.Session(false);
             var result = session.solve(rows, lo, hi, tight)) {
            check(result == null && !session.pending(), "Insufficient memory produced an LP conclusion");
        }
        check(tight.reservedBytes() == 0, "Failed projection leaked");
    }

    private static void weighted() {
        int n = 132;
        var lo = fill(n, ZERO);
        var hi = fill(n, ONE);
        var b = budget(32L << 20);
        var demand = new TreeMap<Integer, BigInteger>();
        var capacity = new TreeMap<Integer, BigInteger>();
        for (int i = 0; i < n; i++) {
            demand.put(i, valueOf(-2 - i % 3));
            capacity.put(i, valueOf(2 + i % 5));
        }
        var rows = List.of(new Constraint(demand, valueOf(-7)), new Constraint(capacity, valueOf(30)));
        try (var reduction = new CountReduction(rows, lo, hi, b)) {
            while (!reduction.step()) {}
            check(!reduction.infeasible() && reduction.variables() == n, "Invalid fixture");
            try (var lp = CountLpSearch.create(reduction, n, b)) {
                check(lp != null, "No weighted solver for intersecting choices");
                CountFrontierChecks.finish(b, 17, lp::step);
                check(lp.counts() != null && !lp.infeasible(), "Lost weighted choice");
                HistoricalCountAssertions.verify(rows, lo, hi, lp.counts());
            }
        }
        check(b.reservedBytes() == 0, "Weighted memory");
    }

    private static void check(boolean valid, String why) {
        if (!valid) throw new AssertionError(why);
    }
}
