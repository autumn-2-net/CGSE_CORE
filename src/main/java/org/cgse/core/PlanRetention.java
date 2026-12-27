// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.concurrent.CancellationException;

/**
 * Arbitration at publication boundaries. Inputs must have passed the owner's
 * checks (including production, startup and original-stock normalization).
 * Never use this class to approve a proposal or promote a domain-local proof.
 */
final class PlanRetention {
    private PlanRetention() {}

    static boolean preview(GraphPlan<?> plan) {
        return plan != null && !plan.missingExact().isEmpty() && switch (plan.result()) {
            case MISSING_INPUT, MISSING_SEED, INCOMPLETE_MODEL -> true;
            default -> false;
        };
    }

    /** The same immutable physical word, binding identity, stock and shortage.
     *  A metadata copy can retain a paid replay. Equal recipe IDs are insufficient. */
    static boolean sameWitness(GraphPlan<?> approved, GraphPlan<?> candidate) {
        return approved != null && candidate != null && (approved == candidate ||
                approved.steps() == candidate.steps() && approved.recipes() == candidate.recipes() &&
                approved.target().equals(candidate.target()) && approved.amount() == candidate.amount() &&
                approved.preserveSeeds() == candidate.preserveSeeds() && approved.seeds() == candidate.seeds() &&
                approved.initialExact() == candidate.initialExact() && approved.missingExact() == candidate.missingExact());
    }

    static boolean usable(GraphPlan<?> plan) {
        return plan != null && (plan.feasible() || preview(plan));
    }

    /** A cut during a secondary probe cannot improve the order by lowering its funded amount. */
    static <K> GraphPlan<K> interrupted(GraphPlan<K> saved, GraphPlan<K> probe) {
        if (!usable(saved)) return probe;
        if (probe != null && probe.feasible() && (!saved.feasible() || probe.amount() > saved.amount()))
            return probe;
        return saved;
    }

    /** An arbitrary Work returning a graph-shaped object has no verified publication contract. */
    static boolean published(PlanningScheduler.Work<?> owner, Object value) {
        GraphPlan<?> plan;
        if (owner instanceof CapturedCatalog<?>.Work && value instanceof CapturedCatalog.Result<?> captured)
            plan = captured.plan();
        else if ((owner instanceof GraphPlanningWork<?> || owner instanceof CatalystPlanningWork<?> ||
                owner instanceof RequestPlanningWork<?>) && value instanceof GraphPlan<?> answer)
            plan = answer;
        else return false;
        return usable(plan) || plan.result() == GraphPlan.Result.INFEASIBLE;
    }

    /** Never use for deadlines. Only a report timestamp is optional. */
    static long reportedElapsed(PlanningBudget account, PlanningBudget budget) {
        try {
            return account.elapsedNanos();
        } catch (RuntimeException fault) {
            secondaryFailure(budget, "report_clock", fault);
            return 0;
        }
    }

    private static Throwable unwrap(RuntimeException failure) {
        Throwable cause = failure;
        while (cause instanceof java.util.concurrent.CompletionException && cause.getCause() != null)
            cause = cause.getCause();
        return cause;
    }

    static PlanningBudget.Exhausted exhaustion(RuntimeException failure) {
        return unwrap(failure) instanceof PlanningBudget.Exhausted limit ? limit : null;
    }

    static void secondaryFailure(PlanningBudget budget, String stage, RuntimeException failure) {
        Throwable cause = unwrap(failure);
        if (cause instanceof CancellationException cancel) throw cancel;
        if (cause instanceof Error error) throw error;
        budget.note(stage, "retained_result; failure=" + failure.getClass().getName());
    }
}
