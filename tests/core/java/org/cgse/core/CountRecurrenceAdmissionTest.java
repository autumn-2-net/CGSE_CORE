// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;

public final class CountRecurrenceAdmissionTest {
    private static final BigInteger ONE = BigInteger.ONE;

    private static GraphRecipe<String> rule(String id, String in, long debit, String out, long credit) {
        return new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>(in, debit)), Map.of(out, credit));
    }

    // An input appears only as a zero-count alternative. Even a consumed
    // configuration on it must not block the active interior insertion.
    private static List<GraphRecipe<String>> rules(int alternatives) {
        List<GraphRecipe<String>> list = new ArrayList<>();
        list.add(rule("deliver", "b", 10, "p", 1));
        for (int i = 0; i < alternatives; i++)
            list.add(new GraphRecipe<>("unused" + i, "unused" + i,
                    List.of(new GraphRecipe.Slot<>("config" + i, 1, 0, true)), Map.of("out" + i, 1L)));
        list.add(rule("restore", "b", 2, "c", 7));
        list.add(new GraphRecipe<>("make", "make",
                List.of(new GraphRecipe.Slot<>("fuel", 1), new GraphRecipe.Slot<>("c", 1)), Map.of("b", 1L)));
        return list;
    }

    private static PlanStep find(List<GraphRecipe<String>> recipes, BigInteger n, PlanningBudget budget, int cancelAt) {
        BigInteger count = n.multiply(BigInteger.valueOf(14));
        var stock = PlanningInventory.exactSnapshot(Map.of("fuel", count, "c", BigInteger.TWO));
        BigInteger[] counts = new BigInteger[recipes.size()];
        java.util.Arrays.fill(counts, BigInteger.ZERO);
        counts[0] = n;
        counts[counts.length - 2] = n.shiftLeft(1);
        counts[counts.length - 1] = count;
        try (var model = CountScheduleInput.fixed(recipes, Map.of("p", n), stock, Set.of(), budget);
             var rec = new CountRecurrence<>(model, counts, budget)) {
            for (int step = 0;; step++) {
                if (step == cancelAt) budget.cancel();
                if (rec.step()) break;
            }
            if (rec.witness() != null) {
                var byId = Map.of("deliver", recipes.get(0), "restore", recipes.get(recipes.size() - 2),
                        "make", recipes.get(recipes.size() - 1));
                var plan = new GraphPlan<>("p", n.longValueExact(), true, rec.witness(), byId, stock,
                        Map.of("c", 2L), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
                PlanVerifier.verify(plan);
                if (!plan.patternTimesExact().equals(Map.of("make", count, "restore", n.shiftLeft(1), "deliver", n)))
                    throw new AssertionError("wrong physical counts");
            }
            return rec.witness();
        } finally {
            if (budget.reservedBytes() != 0) throw new AssertionError("leaked recurrence reservation");
        }
    }

    private static PlanningBudget budget(long work, long bytes) {
        return new PlanningBudget(0, work, bytes, () -> false, System::nanoTime);
    }

    private static void incompatibleFrequencies() {
        var recipes = List.of(rule("a", "x", 1, "p", 1), rule("b", "y", 1, "p", 1), rule("c", "z", 1, "p", 1));
        var stock = Map.of("x", 7L, "y", 6L, "z", 5L);
        var counts = new BigInteger[]{BigInteger.valueOf(7), BigInteger.valueOf(6), BigInteger.valueOf(5)};
        var budget = budget(10_000, 1L << 20);
        try (var model = CountScheduleInput.fixed(recipes, Map.of("p", BigInteger.valueOf(18)), stock, Set.of(), budget)) {
            long baseline = budget.reservedBytes();
            try (var rec = new CountRecurrence<>(model, counts, budget)) {
                if (!rec.step() || rec.witness() != null || budget.reservedBytes() != baseline)
                    throw new AssertionError("incompatible frequencies kept a recurrence frontier");
            }
            try (var schedule = new CountSchedule<>(model, counts, budget)) {
                while (!schedule.step()) {}
                if (schedule.result() != CountSchedule.Result.WITNESS) throw new AssertionError("lost ordinary order");
                var plan = new GraphPlan<>("p", 18, false, schedule.witness(),
                        Map.of("a", recipes.get(0), "b", recipes.get(1), "c", recipes.get(2)),
                        stock, Map.of(), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
                PlanVerifier.verify(plan);
            }
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("leaked failed trial");
    }

    public static void main(String[] args) {
        incompatibleFrequencies();
        var wide = rules(160);
        for (long n : new long[]{1, 1_000_003, Long.MAX_VALUE}) {
            if (find(wide, BigInteger.valueOf(n), budget(100_000, 96L << 10), -1) == null)
                throw new AssertionError("inactive patterns charged as nested program");
        }
        var small = rules(0);
        var measured = budget(100_000, 1L << 20);
        if (find(small, ONE, measured, -1) == null) throw new AssertionError("no interior insertion");
        for (long cut = 1; cut <= measured.searchWork(); ++cut) {
            try { find(small, ONE, budget(cut, 1L << 20), -1); }
            catch (PlanningBudget.Exhausted expected) { /* no proof */ }
        }
        for (int step = 0; step < 4; ++step) {
            try {
                find(small, ONE, budget(100_000, 1L << 20), step);
                throw new AssertionError("missed cancellation");
            } catch (CancellationException expected) { /* all owners must release */ }
        }
        var pressure = budget(100_000, 4096);
        pressure.parked(shortage -> { throw new AssertionError("evicted a parked search"); });
        if (find(small, ONE, pressure, -1) != null) throw new AssertionError("unfunded workspace");
        System.out.println("CountRecurrenceAdmissionTest OK");
    }
}
