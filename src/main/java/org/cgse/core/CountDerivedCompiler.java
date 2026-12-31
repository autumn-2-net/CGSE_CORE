// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.Collection;
import java.util.List;

/** One requested recovery view. Only its completed physical index can be shared. */
final class CountDerivedCompiler<K> implements AutoCloseable {
    private final RecipeCountModel<K> model;
    private final PlanningBudget budget;
    private final Collection<GraphRecipe<K>> view;
    private final CountRecoveryTemplates.Template<K> template;
    private CatalogIndex<K> index;
    private GraphCompiler<K> result;
    private boolean probed, done;
    private long memory;

    CountDerivedCompiler(RecipeCountModel<K> model, Collection<GraphRecipe<K>> view,
                         CountRecoveryTemplates.Template<K> template) {
        this.model = model;
        this.budget = model.budget;
        this.view = view;
        // A priced or entry-specific view has no authority to publish into
        // the structural template, even when its recipe count is unchanged.
        this.template = template != null && template.sameDomain(model) && template.owns(view) ? template : null;
    }

    boolean step() {
        if (done) return true;
        if (!probed && template != null) {
            probed = true;
            budget.cacheScan();
            result = template.compiler(view);
            if (result != null) return done = true;
            if (budget.yieldRequested()) return false;
        }
        if (result == null) try (var costs = budget.trace(PlanningCostTrace.Stage.PREPARE)) {
            if (index == null) {
                if (!reserve(512L + 16L * view.size())) return done = true;
                index = model.derivedIndex(List.copyOf(view));
            }
            do {
                if (!reserve(index.nextBytes())) return done = true;
                if (index.step(budget)) {
                    result = index.result();
                    index = null;
                    break;
                }
            } while (budget.continueTurn());
            if (result == null || template != null && budget.yieldRequested()) return false;
        }
        // The compiler already belongs to this order. Keeping one pointer
        // is optional, and the next order must build privately if declined.
        if (template != null) budget.prepareCache("count_recovery_cache", () -> {
            if (budget.tryCacheScan(1)) template.remember(view, result);
        });
        done = true;
        return true;
    }

    GraphCompiler<K> result() {
        if (!done) throw new IllegalStateException("Incomplete recovery index");
        return result;
    }

    private boolean reserve(long bytes) {
        if (bytes == 0) return true;
        if (!budget.tryReserveSpare(bytes)) return false;
        memory += bytes;
        return true;
    }

    @Override public void close() {
        index = null;
        result = null;
        done = true;
        budget.release(memory);
        memory = 0;
    }
}
