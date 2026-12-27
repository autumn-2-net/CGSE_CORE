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

    /** Compare certificates, never transplant them to a different word.
     * An early goal-only refill can have the same physical cost but no
     * automatic seed annotations. An empty annotation is not a cheaper proof. */
    static boolean strongerSeedEvidence(GraphPlan<?> left, GraphPlan<?> right) {
        var next = left.seedOptimality();
        if (next == null || !next.cardinalityProven()) return false;
        var old = right.seedOptimality();
        return old == null || !old.cardinalityProven() ||
                next.quantitiesParetoProven() && !old.quantitiesParetoProven();
    }

    /** Two approved primaries, but the comparison itself did not finish.
     * No replay, map traversal, or new search is permitted after the cut. */
    static <K> GraphPlan<K> interruptedRefill(GraphPlan<K> saved, GraphPlan<K> current) {
        if (!preview(current)) return saved;
        if (saved == current || saved.feasible()) return saved;
        if (saved.missingExact().size() == 1 && current.missingExact().size() == 1) {
            var entry = saved.missingExact().entrySet().iterator().next();
            var amount = current.missingExact().get(entry.getKey());
            if (amount != null) {
                int cmp = amount.compareTo(entry.getValue());
                if (cmp != 0) return cmp < 0 ? current : saved;
                if (strongerSeedEvidence(current, saved)) return current;
                if (strongerSeedEvidence(saved, current)) return saved;
            }
        }
        return saved.conditionalPreview() && !current.conditionalPreview() ? current : saved;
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
        return conclusive(plan);
    }

    static boolean conclusive(GraphPlan<?> plan) {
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

    static Throwable cause(Throwable failure) {
        while ((failure instanceof java.util.concurrent.CompletionException ||
                failure instanceof java.util.concurrent.ExecutionException) && failure.getCause() != null)
            failure = failure.getCause();
        return failure;
    }

    // A settled join may still be installed when join() threw. Its
    // workers have drained, and the owner can retire a saved result.
    // Keep the handle so re-entry cannot skip an unmerged batch.
    static boolean inFlight(java.util.concurrent.CompletableFuture<?> join) {
        if (join == null) return false;
        if (!join.isDone()) return true;
        if (join.isCompletedExceptionally()) {
            try { join.join(); }
            catch (RuntimeException failure) { checkSignal(failure); }
        }
        return false;
    }

    static PlanningBudget.Exhausted exhaustion(RuntimeException failure) {
        return cause(failure) instanceof PlanningBudget.Exhausted limit ? limit : null;
    }

    static void checkSignal(RuntimeException failure) {
        Throwable cause = cause(failure);
        if (cause instanceof CancellationException cancel) throw cancel;
        if (cause instanceof Error error) throw error;
    }

    /** Only for bookkeeping after an independent result has been verified.
     * Never wrap validation, admission, cancellation or resource release. */
    static void optional(PlanningBudget budget, String stage, Runnable action) {
        try { action.run(); }
        catch (RuntimeException failure) { secondaryFailure(budget, stage, failure); }
    }

    static void secondaryFailure(PlanningBudget budget, String stage, RuntimeException failure) {
        checkSignal(failure);
        budget.note(stage, "retained_result; failure=" + failure.getClass().getName());
    }
}
