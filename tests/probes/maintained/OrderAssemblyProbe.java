// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
// Maintained from OrderAssemblyProbe-b000fd9c6ed1. The original is archived in probes/java.
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

public final class OrderAssemblyProbe {
    private static GraphRecipe<String> recipe(String id, Map<String, Long> in, Map<String, Long> out) {
        return new GraphRecipe<>(id, id, in.entrySet().stream()
                .map(e -> new GraphRecipe.Slot<>(e.getKey(), e.getValue())).toList(), out);
    }

    private static PlanningBudget budget() {
        return new PlanningBudget(0, 40_000_000, 256L << 20, () -> false, System::nanoTime);
    }

    private static void verify(GraphPlan<String> plan, Map<String, GraphRecipe<String>> byId,
                               Map<String, Long> stock, long target) {
        if (plan == null || !plan.status().executable() || !plan.missingExact().isEmpty() || !plan.target().equals("C")
                || plan.amount() != target || !plan.patternTimes().equals(Map.of("grow", 1L, "back", 1L)))
            throw new AssertionError("Expected one of each firing");
        PlanVerifier.verify(plan);
        PlanVerifier.verifyRuntimeInventory(plan);
        var summary = GraphFixtureRegression.summary(plan.steps(), byId, new IdentityHashMap<>());
        summary.need().forEach((k, n) -> {
            if (BigInteger.valueOf(stock.getOrDefault(k, 0L)).compareTo(n) < 0)
                throw new AssertionError("Unfunded " + k);
        });
        if (summary.delta().get("C").longValueExact() + stock.get("C") < target
                || summary.delta().getOrDefault("A", BigInteger.ZERO).signum() != 0)
            throw new AssertionError("Failed to retain two A after delivering C");
    }

    private static boolean assembles(PlanStep word, Map<String, GraphRecipe<String>> byId,
                                     Map<String, Long> stock, PlanningBudget b) {
        // Both orders fire. Starting with back consumes a C seed before growth.
        // Delivering three C then leaves no way to restore that seed.
        var flow = GraphFixtureRegression.summary(word, byId, new IdentityHashMap<>());
        boolean borrowsC = flow.need().getOrDefault("C", BigInteger.ZERO).signum() > 0;
        try (var candidate = new AllocationSearch.Candidate<>(word, byId, "C", 3, stock, Map.of(),
                Set.of(), true, true, false, b, System.nanoTime())) {
            while (!candidate.step()) {}
            if (borrowsC) {
                if (candidate.plan != null) throw new AssertionError("Delivered a protected C seed");
                return false;
            }
            verify(candidate.plan, byId, stock, 3);
            return true;
        }
    }

    public static void main(String[] args) {
        var grow = recipe("grow", Map.of("A", 2L, "B", 3L), Map.of("A", 1L, "C", 3L));
        var back = recipe("back", Map.of("C", 1L), Map.of("A", 1L));
        var stock = Map.of("A", 2L, "B", 3L, "C", 1L);
        var byId = Map.of("back", back, "grow", grow);
        var counts = new BigInteger[]{BigInteger.ONE, BigInteger.ONE};
        var b = budget();
        try (var model = RecipeCountModel.forShell(List.of(back, grow), Map.of("C", BigInteger.valueOf(3)),
                     stock, Set.of(), b);
             var pool = new CountScheduleContinuations<>(model, b);
             var schedule = pool.acquire(counts)) {
            var first = new PlanStep.Batch("back", 1);
            var second = new PlanStep.Batch("grow", 1);
            if (assembles(new PlanStep.Sequence(List.of(first, second)), byId, stock, b)
                    || !assembles(new PlanStep.Sequence(List.of(second, first)), byId, stock, b))
                throw new AssertionError("Lost order-dependent startup constraint");
            while (true) {
                while (!schedule.step()) {}
                if (schedule.result() != CountSchedule.Result.WITNESS)
                    throw new AssertionError("Lost alternative order");
                if (assembles(schedule.witness(), byId, stock, b)) break;
                if (!schedule.retryAfterRejectedWitness()) throw new AssertionError("No continuation");
            }
            pool.remember(counts, schedule.witness());
            if (pool.witness(counts) == null || !assembles(pool.witness(counts), byId, stock, b))
                throw new AssertionError("Invalid cached witness");
        }
        if (b.reservedBytes() != 0) throw new AssertionError("Schedule leak");
        var returned = recipe("back", Map.of("C", 2L), Map.of("A", 1L, "C", 1L));
        var held = Map.of("A", 2L, "B", 3L, "C", 2L);
        for (boolean recovery : List.of(false, true)) for (boolean reverse : List.of(false, true)) {
            var budget = budget();
            var rr = reverse ? List.of(grow, returned) : List.of(returned, grow);
            try (var solver = new IntegerCountSearch<>(new GraphCompiler<>(rr), "C", 4, held, Map.of("A", 2L),
                    Set.of(), Set.of(), true, true, budget, System.nanoTime(), null, recovery)) {
                while (!solver.step()) {}
                if (solver.infeasible()) throw new AssertionError("False infeasibility");
                verify(solver.result(), Map.of("back", returned, "grow", grow), held, 4);
            }
            if (budget.reservedBytes() != 0) throw new AssertionError("Count leak");
        }
    }
}
