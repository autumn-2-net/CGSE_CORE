// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.Map;
import java.util.Set;

/** Native planner; synchronous callers and background workers share one continuation. */
public final class GraphPlanner<K> {

    private final GraphCompiler<K> compiler;

    public GraphPlanner(GraphCompiler<K> compiler) {
        this.compiler = compiler;
    }

    public GraphPlan<K> plan(K target, long amount, Map<K, Long> stock, boolean preserve,
                             boolean forceCraft, PlanningBudget budget) {
        return plan(compiler.mode(), compiler, target, amount, stock, Set.of(), Map.of(), preserve, forceCraft, budget);
    }

    /** Use the same publication and resource semantics in either recipe domain. */
    public static <K> GraphPlan<K> plan(GraphMode mode, GraphCompiler<K> compiler, K target, long amount,
                                        Map<K, Long> stock, Set<K> external, Map<K, Long> seeds,
                                        boolean preserve, boolean forceCraft, PlanningBudget budget) {
        var work = new GraphPlanningWork<>(compiler, target, amount, stock, external, seeds,
                preserve, forceCraft, budget, java.util.Objects.requireNonNull(mode));
        return PlanRetention.solve(work, budget);
    }

    public GraphPlanningWork<K> begin(K target, long amount, Map<K, Long> stock, boolean preserve,
                                      boolean forceCraft, PlanningBudget budget) {
        return new GraphPlanningWork<>(compiler, target, amount, stock, preserve, forceCraft, budget);
    }

    public GraphPlanningWork<K> begin(K target, long amount, Map<K, Long> stock, Set<K> external,
                                      boolean preserve, boolean forceCraft, PlanningBudget budget) {
        return new GraphPlanningWork<>(compiler, target, amount, stock, external, preserve, forceCraft, budget);
    }
}
