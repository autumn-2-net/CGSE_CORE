// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;

/** A stored binding need not occur in a live batch. Only a paid index can say so. */
public final class CapturedActiveBindingsTest {
    private static final int A = 0, B = 1, C = 2, T = 3, E = 4;

    private static GraphRecipe<Integer> make(String name, long cost, int product, long yield) {
        return new GraphRecipe<>(name, name, List.of(new GraphRecipe.Slot<>(A, cost)), Map.of(product, yield));
    }

    private static void check(boolean ok) {
        if (!ok) throw new AssertionError();
    }

    private static GraphPlan<Integer> assemble(boolean preserve, boolean repeat, boolean dormant) {
        var entries = new LinkedHashMap<String, GraphRecipe<Integer>>();
        for (var recipe : List.of(make("left", 9, B, 10), make("right", 7, C, 1), make("idle", 100, E, 1),
                new GraphRecipe<>("pack", "pack", List.of(new GraphRecipe.Slot<>(B, 20),
                        new GraphRecipe.Slot<>(C, 2)), Map.of(T, 1L)))) entries.put(recipe.id(), recipe);
        var steps = new ArrayList<PlanStep>();
        if (dormant) steps.add(new PlanStep.Batch("idle", 0));
        if (repeat) {
            var block = new PlanStep.Sequence(List.of(new PlanStep.Batch("left", 1), new PlanStep.Batch("right", 1)));
            steps.add(new PlanStep.Repeat(block, 2));
        } else {
            steps.add(new PlanStep.Batch("left", 2));
            steps.add(new PlanStep.Batch("right", 2));
        }
        steps.add(new PlanStep.Batch("pack", 1));
        var budget = new PlanningBudget(0, 1_000_000, 16L << 20, () -> false, System::nanoTime);
        GraphPlan<Integer> plan;
        try (var candidate = new AllocationSearch.Candidate<>(new PlanStep.Sequence(steps), entries, T, 1,
                Map.of(A, 23L, B, 2L, E, 1L), Map.of(), Set.of(), preserve, true, true, budget, System.nanoTime())) {
            while (!candidate.step()) {}
            plan = Objects.requireNonNull(candidate.plan);
        }
        check(budget.reservedBytes() == 0);
        var actual = PlanCountComputation.of(plan.steps());
        check(actual.keySet().equals(Set.of("left", "right", "pack")));
        check(actual.values().stream().allMatch(n -> n.signum() > 0));
        var support = plan.activeBindings();
        if (support != null) check(support.equals(actual.keySet()));
        if (preserve && !dormant) check(actual.keySet().equals(support));
        PlanVerifier.verify(plan.fundedForVerification());
        return plan;
    }

    public static void main(String[] args) {
        for (boolean preserve : List.of(true, false)) for (boolean repeat : List.of(true, false))
            for (boolean zero : List.of(true, false)) {
                var p = assemble(preserve, repeat, zero);
                var active = p.activeBindings();
                check(Objects.equals(active, p.reported(p.status(), 0, 0).activeBindings()));
                check(Objects.equals(active, p.reportedInDomain(p.status(), 0, 0).activeBindings()));
                check(Objects.equals(active, p.fundedForVerification().activeBindings()));
                var changed = new LinkedHashMap<>(p.recipes());
                changed.put("new", make("new", 9, E, 2));
                var rebound = GraphPlan.ownedRefill(p, p.steps(), changed, p.initialExact(), p.missingExact(), p.status(), 0);
                if (p.knownPatternTimes() == null) check(rebound.activeBindings() == null);
                var retired = GraphPlan.ownedRefill(p, new PlanStep.Batch("left", 0), p.recipes(),
                        p.initialExact(), p.missingExact(), p.status(), 0);
                check(retired.activeBindings() == null);
                check(retired.patternTimesExact().isEmpty() && retired.activeBindings().isEmpty());
                var handwritten = new GraphPlan<>(T, 1, preserve, p.steps(), changed, p.initialExact(), p.seeds(),
                        p.missingExact(), p.status(), 0, 0);
                check(handwritten.activeBindings() == null);
                check(handwritten.patternTimesExact().keySet().equals(handwritten.activeBindings()));
                check(!handwritten.activeBindings().contains("new"));
            }
    }
}
