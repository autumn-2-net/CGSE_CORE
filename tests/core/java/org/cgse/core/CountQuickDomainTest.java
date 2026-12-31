// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;

import static java.math.BigInteger.*;
import static org.cgse.core.ExactLinearProgram.Constraint;

/** Quick boxes carry endpoints directly, including across a phase handoff. */
public final class CountQuickDomainTest {
    public static void main(String[] args) {
        for (boolean reverse : List.of(false, true)) {
            for (var floor : List.of(ZERO, TWO)) {
                cycle(floor, reverse, false, false);
                cycle(floor, reverse, true, false);
            }
            cycle(TWO, reverse, false, true);
        }
        for (var floor : List.of(ZERO, TWO, ONE.shiftLeft(120))) emptyColumn(floor);
        System.out.println("Quick box handoffs, shifted endpoints and tight memory passed");
    }

    private static PlanningBudget budget(boolean domain) {
        var disabled = new HashSet<String>();
        for (var service : CountAlgorithm.values())
            if (!domain || service != CountAlgorithm.DOMAINS) disabled.add(service.quickId);
        var b = new PlanningBudget(0, 524288, 32L << 10, () -> false, System::nanoTime).disableAlgorithms(disabled);
        b.enableAlgorithmMetrics();
        return b;
    }

    private static long ticks(AlgorithmMetrics snapshot, String suffix) {
        var usage = snapshot.algorithms().get("count_quick_" + suffix);
        return usage == null ? 0 : usage.searchTicks();
    }

    private static void cycle(BigInteger floor, boolean reverse, boolean impossible, boolean cancel) {
        var rows = new ArrayList<Constraint>();
        var demand = new TreeMap<Integer, BigInteger>();
        for (int j = 0; j < 5; j++) {
            rows.add(new Constraint(Map.of(j, ONE, (j + 1) % 5, ONE), floor.shiftLeft(1).add(ONE)));
            demand.put(j, ONE.negate());
        }
        BigInteger need = floor.multiply(valueOf(5)).add(valueOf(impossible ? 3 : 2));
        rows.add(new Constraint(demand, need.negate()));
        if (reverse) Collections.reverse(rows);
        var lo = new BigInteger[5]; Arrays.fill(lo, floor);
        var hi = new BigInteger[5]; Arrays.fill(hi, floor.add(ONE));
        var b = budget(true);
        try (var quick = new CountQuickSolve(rows, lo, hi, b)) {
            while (true) {
                var before = b.algorithmMetrics();
                var owner = new AnytimeQueue(b);
                owner.add(quick, PlanningBudget.WORK_SCALE, 0);
                TaskState state;
                try (var turn = owner.select().begin()) { state = quick.advance(); }
                var after = b.algorithmMetrics();
                long bounds = ticks(after, "bounds") - ticks(before, "bounds");
                long reduction = ticks(after, "reduce") - ticks(before, "reduce");
                long congruence = ticks(after, "congruence") - ticks(before, "congruence");
                if (bounds >= PlanningBudget.WORK_SCALE && reduction > 0 ||
                        reduction >= PlanningBudget.WORK_SCALE && congruence > 0)
                    throw new AssertionError("next phase ran on a spent visit");
                if (state == TaskState.FINISHED) break;
                if (cancel && state == TaskState.YIELDED) b.cancel();
            }
            // Each raised coordinate excludes its two neighbors, so the
            // shifted five-cycle supports exactly two raises at most.
            if (cancel || quick.infeasible() != impossible || (quick.counts() == null) != impossible)
                throw new AssertionError("lost shifted domain");
            if (!impossible) {
                var x = quick.counts();
                if (!Arrays.stream(x).reduce(ZERO, BigInteger::add).equals(need)) throw new AssertionError("demand");
                for (int j = 0; j < x.length; j++)
                    if (x[j].compareTo(lo[j]) < 0 || x[j].compareTo(hi[j]) > 0 ||
                            x[j].add(x[(j + 1) % 5]).compareTo(floor.shiftLeft(1).add(ONE)) > 0)
                        throw new AssertionError("invalid point");
            }
        } catch (CancellationException expected) {
            if (!cancel) throw expected;
        }
        if (b.reservedBytes() != 0) throw new AssertionError("retained phase");
    }

    private static void emptyColumn(BigInteger floor) {
        var b = budget(false);
        try (var quick = new CountQuickSolve(List.of(), new BigInteger[]{floor, floor},
                new BigInteger[]{null, floor.subtract(ONE)}, b)) {
            CountFrontierChecks.finish(b, 1, quick::step);
            if (!quick.infeasible() || quick.counts() != null) throw new AssertionError("empty unused domain");
        }
        if (b.reservedBytes() != 0) throw new AssertionError("empty domain leak");
    }
}
