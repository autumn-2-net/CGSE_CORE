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
}
