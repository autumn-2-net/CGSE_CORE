// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

/**
 * Recheck the selected word and its options in this request's inventory and
 * binding domain. Each approved prefix survives a later rejection or limit.
 * This review has no source search or inventory-proof authority.
 */
final class GraphDeliveryReview<K> implements AutoCloseable {
    private final VerifiedChoices<K> choices;
    private final K target;
    private final long amount;
    private final boolean preserve;
    private final PlanningBudget budget;
    private final RefillWitnessCheck<K> check;
    private String rejection;

    GraphDeliveryReview(GraphPlan<K> plan, boolean primaryApproved, K target, long amount, boolean preserve,
                        PlanningBudget budget, RefillWitnessCheck<K> check) {
        choices = new VerifiedChoices<>(plan, budget, null, null);
        this.target = target;
        this.amount = amount;
        this.preserve = preserve;
        this.budget = budget;
        this.check = check;
        if (primaryApproved) choices.advance(plan);
    }

    GraphPlan<K> prefix() { return choices.result(); }
    String rejection() { return prefix() == null ? rejection : null; }

    TaskState advance() {
        var subject = choices.current();
        if (subject == null) return TaskState.FINISHED;
        if (!target.equals(subject.target()) || subject.amount() != amount || subject.preserveSeeds() != preserve)
            return reject("request_scope");
        // A quoted bill belongs to the current order. Recheck it exactly,
        // including startup, without importing or rewriting its quantities.
        if (!check.reprice(subject)) return TaskState.RUNNABLE;
        if (!check.accepted()) return reject(check.rejection());
        if (check.netProduction(subject)) subject.markNetProductionVerified();
        return consume(subject);
    }

    private TaskState reject(String reason) {
        budget.operation(PlanningBudget.Operation.SCAN, 0);
        if (choices.primary()) rejection = reason;
        budget.note("force_craft", (choices.primary() ? "final_refill_rejected; reason=" : "alternative_rejected; reason=") + reason);
        return consume(null);
    }

    private TaskState consume(GraphPlan<K> verified) {
        boolean done = choices.advance(verified);
        check.reset();
        return done ? TaskState.FINISHED : TaskState.RUNNABLE;
    }

    @Override
    public void close() { check.reset(); }
}
