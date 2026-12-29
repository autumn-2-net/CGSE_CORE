// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicInteger;

import static java.math.BigInteger.*;

/** Known primal and dual values on both sides of the scalar batch boundary. */
public final class NumericPivotBatchTest {
    private record Model(List<ExactLinearProgram.Constraint> rows, BigInteger[] costs,
                         int entering, int binding, int amount) {}

    private static Model model(int sample, Random random) {
        int n = 1 + random.nextInt(sample % 8 == 0 ? 260 : 64);
        if (sample % 32 == 0) n = 255 + sample / 32 % 3;
        int m = 1 + random.nextInt(12);
        int column = random.nextInt(n), binding = random.nextInt(m), amount = random.nextInt(24) + 1;
        var costs = new BigInteger[n];
        Arrays.fill(costs, ONE.negate());
        costs[column] = ONE;
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        for (int i = 0; i < m; i++) {
            var terms = new LinkedHashMap<Integer, BigInteger>();
            for (int j = 0; j < n; j++) {
                if ((sample & 1) == 0 || random.nextBoolean()) terms.put(j, valueOf(1 + random.nextInt(31)));
            }
            terms.put(column, TWO);
            rows.add(new ExactLinearProgram.Constraint(terms, valueOf(2L * amount + (i == binding ? 0 : 1 + random.nextInt(9)))));
        }
        return new Model(List.copyOf(rows), costs, column, binding, amount);
    }

    private static CountNumericRelaxation.Result run(Model model, PlanningBudget budget, boolean sliced) {
        try (var session = new CountNumericRelaxation.Session(true)) {
            CountNumericRelaxation.Result result;
            do {
                result = sliced ? LpTurns.visit(budget, () -> session.solve(model.costs.length, model.rows, model.costs, budget))
                                : session.solve(model.costs.length, model.rows, model.costs, budget);
                if (session.pending() && result != null) throw new AssertionError("Incomplete pivot escaped");
            } while (session.pending());
            if (result == null || result.phaseOneInfeasible()) throw new AssertionError("Missing optimum");
            // All nonbasic costs are negative and coefficients nonnegative.
            // This unique binding row prices the only profitable column.
            for (int i = 0; i < model.costs.length; i++)
                if (Math.abs(result.point()[i] - (i == model.entering ? model.amount : 0)) > 1e-9)
                    throw new AssertionError("Invalid optimum");
            for (int i = 0; i < model.rows.size(); i++)
                if (Math.abs(result.dual()[i] - (i == model.binding ? 0.5 : 0)) > 1e-9)
                    throw new AssertionError("Invalid price");
            return result;
        } finally {
            if (budget.reservedBytes() != 0) throw new AssertionError("Pivot workspace leaked");
        }
    }

    // Detect unbilled visits directly. Looking only at final counters cannot
    // tell whether a numerical loop performed work before its first debit.
    private static void prepaid(boolean sparse, int limit) {
        var budget = new PlanningBudget(0, limit, () -> false);
        final int scalarsPerUnit = 16;
        var reads = new AtomicInteger();
        var unit = new BigInteger("1") {
            @Override public double doubleValue() {
                if (reads.incrementAndGet() > budget.searchWork() * scalarsPerUnit)
                    throw new AssertionError("Unpaid coefficient conversion");
                return 1.0;
            }
        };
        var costs = new BigInteger[257];
        Arrays.fill(costs, unit);
        var terms = new LinkedHashMap<Integer, BigInteger>();
        for (int j = 0; j < costs.length; j++) terms.put(j, unit);
        var rows = List.of(new ExactLinearProgram.Constraint(terms, ONE));
        try (var revised = new CountSparseRelaxation(true)) {
            if (sparse) revised.solve(costs.length, rows, costs, budget);
            else CountNumericRelaxation.solve(costs.length, rows, costs, budget);
            throw new AssertionError("Insufficient budget accepted");
        } catch (PlanningBudget.Exhausted stop) {
            if (stop.limit() != PlanningBudget.Limit.SEARCH_LIMIT) throw stop;
            if (reads.get() == 0 || reads.get() > limit * scalarsPerUnit)
                throw new AssertionError("Inconsistent scalar prefix");
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("Interrupted setup leaked");
    }

    public static void main(String[] args) {
        for (int limit : new int[]{1, 4, 12}) {
            prepaid(false, limit);
            prepaid(true, limit);
        }
        var random = new Random(2026101407L);
        int cancelled = 0, limited = 0;
        for (int sample = 0; sample < 4096; sample++) {
            var model = model(sample, random);
            var original = new PlanningBudget(0, 1_000_000, () -> false);
            var expected = run(model, original, false);
            long paid = original.searchWork();
            var measured = new PlanningBudget(0, paid, () -> false);
            var actual = run(model, measured, true);
            if (measured.searchWork() != paid || !Arrays.equals(expected.point(), actual.point())
                    || !Arrays.equals(expected.dual(), actual.dual()))
                throw new AssertionError("Handoff changed a pivot or its cost at " + sample);
            if (sample % 7 == 0 && paid > 1) {
                try {
                    run(model, new PlanningBudget(0, paid - 1, () -> false), true);
                    throw new AssertionError("Unfunded pivot");
                } catch (PlanningBudget.Exhausted stop) {
                    if (stop.limit() != PlanningBudget.Limit.SEARCH_LIMIT) throw stop;
                    limited++;
                }
            }
            if (sample % 11 == 0) {
                var remaining = new AtomicInteger(1 + random.nextInt(6));
                try { run(model, new PlanningBudget(0, paid, () -> remaining.decrementAndGet() <= 0), true); }
                catch (CancellationException expectedStop) { cancelled++; }
            }
        }
        if (limited < 100 || cancelled < 100) throw new AssertionError("Insufficient interruption coverage");
        System.out.println("4096 one-pivot oracles, limited=" + limited + ", cancelled=" + cancelled);
    }
}
