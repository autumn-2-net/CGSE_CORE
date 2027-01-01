// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;

/** Captured recipe values only. Sorting/indexing runs on a planner, never against the live world. */
public final class PreparedCatalog<K> {

    private final List<GraphRecipe<K>> recipes;
    private final Map<String, Integer> priorities;
    private volatile GraphCompiler<K> compiled;

    public PreparedCatalog(List<GraphRecipe<K>> recipes, Map<String, Integer> priorities) {
        this.recipes = List.copyOf(recipes);
        this.priorities = Map.copyOf(priorities);
    }

    public int size() {
        return recipes.size();
    }

    public Build build(PlanningBudget budget) {
        return new Build(budget);
    }

    public final class Build implements PlanningScheduler.Cursor<GraphCompiler<K>> {

        private final PlanningBudget budget;
        private final NavigableMap<Integer, List<GraphRecipe<K>>> buckets = new TreeMap<>(Comparator.reverseOrder());
        private final List<GraphRecipe<K>> sorted = new ArrayList<>();
        private int cursor;
        private Iterator<List<GraphRecipe<K>>> groups;
        private Iterator<GraphRecipe<K>> group;
        private CatalogIndex<K> indexing;
        private GraphCompiler<K> result;

        private Build(PlanningBudget budget) {
            this.budget = budget;
        }

        PlanningBudget ownerBudget() { return budget; }

        @Override
        public TaskTransition resume(PlanningScheduler.Slice slice) {
            // Admit first. A lookup can use up a one-step visit's remaining service.
            if (slice != null && !slice.nextUncharged()) return TaskTransition.YIELDED;
            budget.cacheScan();
            var ready = compiled;
            if (ready != null) {
                result = ready;
                return TaskTransition.FINISHED;
            }
            budget.phase(PlanningBudget.Phase.BUILD);
            for (int batch = 0; batch < 32; batch++) {
                if (cursor < recipes.size()) {
                    budget.compilationCharge(1);
                    var recipe = recipes.get(cursor++);
                    buckets.computeIfAbsent(priorities.getOrDefault(recipe.binding(), Integer.MIN_VALUE), ignored -> new ArrayList<>()).add(recipe);
                } else if (indexing == null) {
                    if (groups == null) groups = buckets.values().iterator();
                    if (group != null && group.hasNext()) { budget.compilationCharge(1); sorted.add(group.next()); }
                    else if (groups.hasNext()) { budget.compilationCharge(1); group = groups.next().iterator(); }
                    else indexing = new CatalogIndex<>(sorted);
                } else if (indexing.step(budget)) {
                    // Publish the completed index by reference, or borrow a concurrent winner.
                    budget.cacheScan();
                    synchronized (PreparedCatalog.this) {
                        if (compiled == null) compiled = indexing.result();
                        result = compiled;
                    }
                    return TaskTransition.FINISHED;
                }
            }
            return TaskTransition.RUNNABLE;
        }

        @Override
        public GraphCompiler<K> result() {
            if (result == null) throw new IllegalStateException("Catalog preparation incomplete");
            return result;
        }
    }
}
