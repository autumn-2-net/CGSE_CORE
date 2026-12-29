// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;

/** Two co-products share two finite inputs. The first feasible rounding
 * can also hide a cheaper, physically feasible terminal bill. */
public final class CountDemandCornerTest {
    private static final int[][] MIX = {
            {-9, -5, -12, -12, -9}, {-10, -11, -2, -9, -7},
            {9, 8, 2, 3, 9}, {5, 10, 9, 2, 1}};
    private static final int[][] TIGHT = {
            {-10, -1, -2, -6, -11, -11}, {-6, -3, -10, -6, -6, -8},
            {5, 9, 9, 1, 9, 9}, {8, 3, 12, 5, 9, 10}};
    private static final int WORK = 120_000;

    public static void main(String[] args) {
        compare();
        long beforeLastCharge = repair(-1);
        if (beforeLastCharge <= 0) throw new AssertionError("No interruptible late proposal");
        repair(beforeLastCharge);
        physical();
        System.out.println("CountDemandCornerTest PASS");
    }

    private static List<ExactLinearProgram.Constraint> constraints(int[][] columns, int... witness) {
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        for (var row : columns) {
            var terms = new LinkedHashMap<Integer, BigInteger>();
            long limit = 0;
            for (int i = 0; i < row.length; i++) {
                terms.put(i, BigInteger.valueOf(row[i]));
                limit += (long) row[i] * witness[i];
            }
            rows.add(new ExactLinearProgram.Constraint(terms, BigInteger.valueOf(limit)));
        }
        return rows;
    }

    private static int[] checked(List<ExactLinearProgram.Constraint> rows, BigInteger[] point) {
        if (point == null) throw new AssertionError("Missing integer point");
        int[] totals = new int[rows.size()];
        for (int j = 0; j < rows.size(); j++) {
            var row = rows.get(j);
            var value = BigInteger.ZERO;
            for (var entry : row.terms().entrySet()) {
                var count = point[entry.getKey()];
                if (count.signum() < 0) throw new AssertionError("Negative batch count");
                value = value.add(entry.getValue().multiply(count));
            }
            if (value.compareTo(row.upper()) > 0) throw new AssertionError("Violation of row " + j);
            totals[j] = value.intValueExact();
        }
        return totals;
    }

    private static void compare() {
        var rows = constraints(MIX, 3, 7, 7, 1, 5);
        var budget = budget(new AtomicBoolean());
        try (var p = new CountDemandProjection(5, rows, budget, true)) {
            while (!p.step()) {}
            var first = p.result();
            var before = checked(rows, first);
            long used = p.work();
            if (!p.compareFloor()) throw new AssertionError("Second rounding unavailable");
            while (!p.step()) {}
            var after = checked(rows, p.result());
            if (before[2] <= after[2] || before[3] <= after[3] || !Arrays.equals(before, checked(rows, first)))
                throw new AssertionError("Missing improvement or mutated incumbent");
            if (p.compareFloor() || used >= p.work() || p.work() > WORK + 1)
                throw new AssertionError("Retried twice or reset work");
        }
        released(budget);
    }

    // Calibrate a late interruption using work spent on the same
    // constraints. The interrupted run must not publish a partial point.
    private static long repair(long cut) {
        var rows = constraints(TIGHT, 4, 1, 2, 2, 3, 6);
        var stop = new AtomicBoolean();
        var budget = budget(stop);
        long last = -1;
        try (var p = new CountDemandProjection(6, rows, budget, true)) {
            while (true) {
                long before = p.work();
                if (cut >= 0 && before >= cut) stop.set(true);
                boolean done;
                try {
                    done = p.step();
                } catch (CancellationException cancelled) {
                    if (p.result() != null) throw new AssertionError("Cancelled proposal published");
                    if (!stop.get()) throw cancelled;
                    return last;
                }
                if (p.work() > before) last = before;
                if (!done) continue;
                if (cut >= 0 || p.compareFloor()) throw new AssertionError("Invalid continuation");
                checked(rows, p.result());
                break;
            }
        } finally { released(budget); }
        return last;
    }

    private static void physical() {
        var recipes = new ArrayList<GraphRecipe<String>>();
        recipes.add(recipe("finish", "x", 203, "y", 165, Map.of("goal", 1L)));
        for (int i = 0; i < MIX[0].length; i++)
            recipes.add(recipe("pair" + i, "a", MIX[2][i], "b", MIX[3][i],
                    Map.of("x", -(long) MIX[0][i], "y", -(long) MIX[1][i])));
        var budget = budget(new AtomicBoolean());
        try (var search = new CountDemandSearch<>(new GraphCompiler<>(recipes), "goal", 1, Map.of(),
                Set.of("a", "b"), Map.of(), Set.of(), true, true, budget, System.nanoTime())
                .terminalBoundary(Set.of())) {
            search.keepCorner();
            while (!search.step()) {}
            var first = search.result();
            verify(first);
            if (!search.compareFloor(first.missingExact())) throw new AssertionError("Lost schedule continuation");
            while (!search.step()) {}
            var second = search.result();
            verify(second);
            for (var key : List.of("a", "b"))
                if (second.missingExact().get(key).compareTo(first.missingExact().get(key)) >= 0)
                    throw new AssertionError("Physical debit did not decrease for " + key);
            verify(first);
        }
        released(budget);
    }

    private static GraphRecipe<String> recipe(String id, String a, int x, String b, int y, Map<String, Long> out) {
        return new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>(a, x), new GraphRecipe.Slot<>(b, y)), out);
    }

    private static void verify(GraphPlan<String> plan) {
        if (plan == null || !plan.missingExact().keySet().equals(Set.of("a", "b")) ||
                !plan.initialExact().equals(plan.missingExact())) throw new AssertionError("Wrong purchase boundary");
        PlanVerifier.verify(plan.fundedForVerification());
    }

    private static PlanningBudget budget(AtomicBoolean stop) {
        return new PlanningBudget(0, 1_000_000, 1_000_000, 0, 16L << 20, stop::get, System::nanoTime);
    }

    private static void released(PlanningBudget budget) {
        if (budget.reservedBytes() != 0) throw new AssertionError("Retained " + budget.reservedBytes());
    }
}
