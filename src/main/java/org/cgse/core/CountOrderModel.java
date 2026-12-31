// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.Set;

/** One full order, one coordinator. The source explanation and the integer
 * tree can alternate preparation visits. Neither owns a partial matrix.
 * There is no lookup by structural similarity or transfer from a projection. */
final class CountOrderModel<K> implements AutoCloseable {
    final CapturedBounds.Order<K> order;
    final GraphCompiler<K> compiler;
    final PlanningBudget budget;
    final OrderProofs<K> proofs;
    private final PlanningBudget.Charges charges = new PlanningBudget.Charges();
    private CountModelCompilation<K> building;
    private RecipeCountModel<K> model;
    private long work, declinedAt = -1;

    CountOrderModel(GraphCompiler<K> compiler, CapturedBounds.Order<K> order, PlanningBudget budget, OrderProofs<K> proofs) {
        this.compiler = compiler;
        this.order = order;
        this.budget = budget;
        this.proofs = proofs;
        building = new CountModelCompilation<>(compiler, order.target(), order.amount(), order.stock(), order.required(),
                order.external(), Set.of(), order.force(), false, budget);
    }

    boolean step() {
        if (building == null) return true;
        long start = budget.threadTicks();
        try {
            if (!building.step()) return false;
            model = building.take();
            building.close();
            building = null;
            if (model != null) proofs.adopt(model);
            else declinedAt = budget.availableBytes();
            return true;
        } finally { work += charges.add(budget, start); }
    }

    RecipeCountModel<K> model() { return model; }
    long work() { return work; }
    boolean canRetry() { return declinedAt >= 0 && budget.availableBytes() > declinedAt; }

    @Override public void close() {
        if (building != null) building.close();
        building = null;
        // An earlier scout may already own differently ordered coordinates.
        // Only a matrix adopted by the proof pool shares that pool's lifetime.
        if (model != null && proofs.model != model) model.close();
        model = null;
    }
}
