// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.*;

/** The same paid search may move between owners; neither their other
 * work nor partial scan ticks belong to the packing frontier. */
public final class CountPackingScheduleTest {
    public static void main(String[] args) throws Exception {
        var worker = Executors.newSingleThreadExecutor();
        try {
            for (int width : new int[] {64, 192}) {
                var view = planted(width);
                var direct = prefix(view, null);
                var moved = prefix(view, worker);
                check(direct.equals(moved), "Owner changed the isolated trajectory");
            }
        } finally { worker.shutdownNow(); }
    }

    private record Run(List<BigInteger> counts, long work, long progress) {}

    private static Run prefix(CountModelViews.View view, ExecutorService worker) throws Exception {
        var budget = new PlanningBudget(0, 8_000_000, 64L << 20, () -> false, System::nanoTime);
        var meter = new PlanningBudget.Meter();
        try (var offer = CountPackingChecks.prepare(view, budget); var core = offer.start(budget)) {
            long initial = core.work();
            for (int turn = 0; turn < 32; turn++) {
                final int visit = turn;
                Callable<Boolean> service = () -> {
                    budget.wordOperations(visit + 1, worker == null ? 0 : 3 * visit + 1);
                    try (var scope = meter.enter(budget)) {
                        return CountFrontierChecks.visit(budget, 4096, core::step);
                    }
                };
                boolean done = worker != null && (turn & 1) != 0
                        ? worker.submit(service).get(30, TimeUnit.SECONDS) : service.call();
                check(core.work() == initial + meter.work(), "Unrelated work in the table score");
                if (done) break;
            }
            if (core.counts() != null) {
                for (var row : view.rows()) {
                    BigInteger sum = BigInteger.ZERO;
                    for (var term : row.terms().entrySet()) {
                        var x = core.counts()[term.getKey()];
                        check(x.signum() >= 0 && x.compareTo(BigInteger.ONE) <= 0, "Invalid binary assignment");
                        sum = sum.add(x.multiply(term.getValue()));
                    }
                    check(sum.compareTo(row.upper()) <= 0, "Invalid original row");
                }
            }
            check(meter.work() > 0 && core.progress() > 0, "No service");
            return new Run(core.counts() == null ? List.of() : List.of(core.counts()), core.work(), core.progress());
        } finally { check(budget.reservedBytes() == 0, "Owner retained completed or paused state"); }
    }

    // Selecting exactly the even columns supplies the target.
    private static CountModelViews.View planted(int n) {
        var lo = new BigInteger[n]; var hi = new BigInteger[n];
        Arrays.fill(lo, BigInteger.ZERO); Arrays.fill(hi, BigInteger.ONE);
        var random = new Random(161017); var rows = new ArrayList<ExactLinearProgram.Constraint>();
        var demand = new TreeMap<Integer, BigInteger>(); var target = BigInteger.ZERO;
        for (int r = 0; r < 5; r++) {
            var terms = new TreeMap<Integer, BigInteger>(); var capacity = BigInteger.ZERO;
            for (int i = 0; i < n; i++) {
                var a = BigInteger.valueOf(1 + random.nextInt(100)); terms.put(i, a);
                demand.merge(i, a.negate(), BigInteger::add);
                if (i % 2 == 0) capacity = capacity.add(a);
            }
            rows.add(new ExactLinearProgram.Constraint(terms, capacity)); target = target.add(capacity);
        }
        rows.add(new ExactLinearProgram.Constraint(demand, target.negate()));
        return new CountModelViews.View("competing-work", rows, lo, hi,
                new CountModelViews.Shape(n, 6L * n, 64, n), null, CountModelViews.Semantics.EQUIVALENT, null);
    }

    private static void check(boolean condition, String message) { if (!condition) throw new AssertionError(message); }
}
