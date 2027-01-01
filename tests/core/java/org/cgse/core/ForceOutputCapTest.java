// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;

/** A strict output cap can settle a wide forced-production word before count search. */
public final class ForceOutputCapTest {
    private static final long MEMORY = 32L << 20;

    private static void check(boolean valid, String message) {
        if (!valid) throw new AssertionError(message);
    }

    private static void run(boolean atomic, boolean redundant) {
        long amount = atomic ? 3 : 6;
        var stock = atomic ? Map.of(0, 1L, 99, 1L) : Map.of(0, redundant ? 3L : 2L, 1, 1L);
        Map<String, GraphRecipe<Integer>> recipes = new LinkedHashMap<>();
        List<PlanStep> steps = new ArrayList<>();
        for (int i = atomic ? 0 : 1; i < 96; i++) {
            var id = "p" + i;
            recipes.put(id, new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>(i, 1, 0)), Map.of(i + 1, 1L)));
        }
        // With gross 4+3 and gain 3+1 no subset of gross <=5 can deliver gain 4.
        // With gross 5+1 and gain 3+0 the first firing alone delivers gain 3.
        recipes.put("emit", new GraphRecipe<>("emit", "emit", List.of(new GraphRecipe.Slot<>(96, 1, 0),
                new GraphRecipe.Slot<>(atomic ? 99 : 0, redundant ? 2 : 1, 1)), Map.of(0, atomic ? 3L : redundant ? 5L : 4L)));
        if (!atomic) recipes.put("last", new GraphRecipe<>("last", "last",
                List.of(new GraphRecipe.Slot<>(0, redundant ? 1 : 2, 0)), Map.of(0, redundant ? 1L : 3L)));
        recipes.keySet().forEach(id -> steps.add(new PlanStep.Batch(id, 1)));
        var plan = new GraphPlan<>(0, amount, false, new PlanStep.Sequence(steps), recipes, stock, Map.of(), Map.of(),
                PlanningStatus.funded(), 0, 0);
        var budget = new PlanningBudget(0, 262144, MEMORY, () -> false, System::nanoTime);
        budget.start();
        try (var verified = new PlanVerification<>(plan, budget)) {
            while (!verified.step()) {}
            try (var proof = new ForceCraftProof<>(plan, verified, Map.of(), budget)) {
                while (!proof.step()) {}
                check(proof.proved() != redundant, "Incorrect indispensable output");
            }
        }
        check(budget.reservedBytes() == 0, "Leaked production check");
        var compiler = new GraphCompiler<>(List.copyOf(recipes.values()));
        var order = new CapturedBounds.Order<>(0, amount, stock, Set.of(), Map.of(), true);
        var subject = CapturedProof.Subject.fixed(compiler, order, false, GraphMode.FULL, true);
        var cert = CapturedProof.Receipt.live(subject, plan, null).certificate(100000, MEMORY);
        var target = CapturedProof.fixedTarget(compiler, 0, amount, stock, Set.of(), Map.of(),
                false, true, GraphMode.FULL, true, 100000, MEMORY);
        var replay = CapturedProof.verifyAgainst(cert, target, redundant ? 100000 : 2048, MEMORY);
        check(replay.anchored() && (replay.execution() == CountProof.Verdict.VERIFIED) != redundant,
                "Detached replay lost the strict cap");
        if (atomic) {
            var graph = new PlanningBudget(0, 262144, MEMORY, () -> false, System::nanoTime);
            var result = new GraphPlanner<>(compiler).plan(0, amount, stock, false, true, graph);
            check(result.status().executable() && result.patternTimesExact().equals(plan.patternTimesExact()), "Lost physical chain");
            check(graph.reservedBytes() == 0, "Leaked graph workspace");
        }
    }

    public static void main(String[] args) {
        run(true, false);
        run(false, false);
        run(false, true);
        System.out.println("ForceOutputCapTest PASS");
    }
}
