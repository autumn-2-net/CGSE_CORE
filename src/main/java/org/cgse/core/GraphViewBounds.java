// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;

/**
 * Necessary material bounds for one complete selected proposal graph. A local
 * region is insufficient: another selected region may supply its coproducts.
 * Neither an interrupted check nor a contradiction is a full-catalog proof.
 */
final class GraphViewBounds<K> implements AutoCloseable {
    private final PlanningBudget budget;
    private long memory;
    private RecipeCountModel<K> model;
    private CountBounds bounds;
    private RecipeCountModel.Shell<K> building;
    private RecipeCountModel<K>.Production production;
    private K forced;
    private long amount;
    private boolean complete, blocked;

    static <K> GraphViewBounds<K> create(GraphCompiler.Compiled<K> graph, K target, long amount,
                                       Map<K, Long> stock, Map<K, Long> seeds, Set<K> external, boolean force,
                                       PlanningBudget budget) {
        long bytes = 512L + 32L * graph.recipes().size() + 128L * (seeds.size() + 1L);
        if (force && !external.contains(target)) bytes += 2L * (128L + 96L * graph.recipes().size());
        if (!budget.tryReserve(bytes)) return null;
        var check = new GraphViewBounds<K>(budget, bytes);
        try {
            check.building = new RecipeCountModel.Shell<>(graph.recipes().values(), target, amount, seeds,
                    stock, external, budget);
            if (force && !external.contains(target)) {
                check.forced = target;
                check.amount = amount;
            }
            return check;
        } catch (RuntimeException | Error failure) {
            check.close();
            throw failure;
        }
    }

    private GraphViewBounds(PlanningBudget budget, long memory) {
        this.budget = budget;
        this.memory = memory;
    }

    boolean step() {
        if (complete) return true;
        budget.checkpoint();
        if (building != null) {
            if (!building.step()) return false;
            model = building.take();
            building.close();
            building = null;
            if (model == null) return complete = true;
            if (forced != null) production = model.new Production(forced, amount);
            if (budget.yieldRequested()) return false;
        }
        if (production != null) {
            if (!production.step()) return false;
            production.close();
            production = null;
            if (budget.yieldRequested()) return false;
        }
        if (bounds == null) bounds = CountBounds.propagationOnly(model.recipes.size(), model.constraints, budget);
        if (!bounds.blocked() && !bounds.step()) return false;
        blocked = bounds.blocked();
        return complete = true;
    }

    boolean blocked() { return blocked; }

    @Override public void close() {
        if (building != null) building.close();
        building = null;
        if (production != null) production.close();
        production = null;
        if (bounds != null) bounds.close();
        if (model != null) model.close();
        bounds = null;
        model = null;
        budget.release(memory);
        memory = 0;
        complete = true;
    }
}
