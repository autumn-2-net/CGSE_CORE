// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.List;
import java.util.Map;

/**
 * Drive a real NEXT support with no stock and no new loans. Stop on the first
 * compilation charge of the selected child and compare the owner handoff path.
 * Reflection observes which continuation is active. No search state is injected.
 */
public final class CapturedStopScopeTest {
    private static CapturedCatalog<String> capture(boolean complete) {
        var slot = new CapturedRecipe.Input<>(1, List.of(
                new CapturedRecipe.Candidate<>(new CapturedRecipe.Amount<>("red", 1), null, false),
                new CapturedRecipe.Candidate<>(new CapturedRecipe.Amount<>("green", 1), null, false)));
        var recipe = new CapturedRecipe<>(List.of(slot), List.of(new CapturedRecipe.Amount<>("part", 1)), true, false);
        return new CapturedCatalog<>(List.of(new CapturedCatalog.Entry<>("make", "make", recipe)), complete);
    }

    public static void main(String[] args) throws Exception {
        for (String name : args.length == 0 ? new String[]{"handoff", "unknown", "inline"} : args) {
            for (var mode : GraphMode.values()) {
                run(name, mode, false);
                run(name, mode, true);
            }
        }
    }

    private static void run(String test, GraphMode mode, boolean complete) throws Exception {
        var b = new PlanningBudget(0, 1_000_000, 1_000_000, 0, 64L << 20, () -> false, System::nanoTime, true);
        try (var w = capture(complete).begin("part", 1, Map.of(), false, true, b).graphMode(mode).conditionalPreviews(false)) {
            var child = w.getClass().getDeclaredField("solving");
            var symbolic = w.getClass().getDeclaredField("symbolic");
            child.setAccessible(true);
            symbolic.setAccessible(true);
            while (child.get(w) == null) {
                if (w.step()) throw new AssertionError("Support not reached: " + w.result().plan().result());
            }
            if (symbolic.get(w) == null || w.coverage().complete()) throw new AssertionError("Expected symbolic trial");
            var wanted = GraphPlan.Result.SEARCH_LIMIT;
            switch (test) {
                case "handoff" -> w.limited(new PlanningBudget.Exhausted(PlanningBudget.Limit.SEARCH_LIMIT));
                case "inline" -> {
                    b.compilationCharge(b.remainingCompilationWork());
                    while (!w.step()) {}
                    if (b.lastObservedLimit() != PlanningBudget.Limit.SEARCH_LIMIT) throw new AssertionError("No compilation stop");
                }
                case "unknown" -> {
                    wanted = complete && mode == GraphMode.FULL ? GraphPlan.Result.INFEASIBLE : GraphPlan.Result.UNKNOWN;
                    while (!w.step()) {}
                }
                default -> throw new IllegalArgumentException(test);
            }
            var answer = w.result();
            var plan = answer.plan();
            System.out.println(test + " " + mode + " " + plan.result() + " " + b.failureDetail());
            boolean proved = wanted == GraphPlan.Result.INFEASIBLE;
            var replay = CapturedProof.verifyAgainst(w.certificate(100_000, 1 << 20),
                    w.proofTarget(100_000, 1 << 20), 100_000, 1 << 20);
            if (answer.coverage().complete() || w.originalProofComplete() != proved || w.latest().originalInfeasible() != proved ||
                    replay.checked().contains(CapturedProof.Claim.ORIGINAL_INFEASIBLE) != proved || !plan.missingExact().isEmpty()
                    || plan.feasible() || plan.result() != wanted) throw new AssertionError("Wanted " + wanted);
        }
        if (b.reservedBytes() != 0) throw new AssertionError("Leaked reservation " + b.reservedBytes());
    }
}
