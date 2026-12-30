// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

/** Drive an optional program proposal without misclassifying a rejected one. */
final class ProgramChecks {
    private ProgramChecks() {}

    static PlanStep run(PlanTransform strategy) {
        try (strategy) {
            while (!strategy.step()) {}
            return strategy.result();
        }
    }

    static <K> PlanStep prune(PlanStep word, java.util.Map<String, GraphRecipe<K>> recipes, PlanningBudget budget) {
        return run(new PlanFlowPruning<>(word, recipes, budget));
    }

    static PlanStep factor(PlanStep original, PlanningBudget budget) {
        return run(new PlanFactor(original, budget));
    }

    static <K> PlanStep sources(PlanStep word, java.util.Map<String, GraphRecipe<K>> recipes, PlanningBudget budget) {
        return sources(word, recipes, budget, null, 0L, java.util.Map.of(), false);
    }

    static <K> PlanStep sources(PlanStep word, java.util.Map<String, GraphRecipe<K>> recipes, PlanningBudget budget,
                                K target, long amount, java.util.Map<K, Long> seeds, boolean preserve) {
        return run(new PlanSourceCycles<>(word, recipes, budget, target, amount, seeds, preserve, null, Long.MAX_VALUE));
    }

    /** Small fixtures only. Test the observable suffix dispatches, regardless of program nesting. */
    static boolean serialSuffix(PlanStep step, java.util.Set<String> sources, java.util.Set<String> rest) {
        var pending = new java.util.ArrayDeque<PlanStep>();
        var dispatched = new java.util.HashSet<String>();
        pending.push(step);
        while (!pending.isEmpty()) {
            var item = pending.pop();
            if (item instanceof PlanStep.Batch batch) {
                if (sources.contains(batch.recipe())) {
                    if (!dispatched.isEmpty()) return false;
                } else if (!dispatched.add(batch.recipe())) return false;
            } else if (item instanceof PlanStep.Repeat repeat) {
                if (repeat.times() > 1000) throw new AssertionError("Unexpected firing count");
                for (long i = 0; i < repeat.times(); i++) pending.push(repeat.body());
            } else {
                var children = ((PlanStep.Sequence) item).children();
                for (int i = children.size() - 1; i >= 0; --i) pending.push(children.get(i));
            }
        }
        return dispatched.equals(rest);
    }
}
