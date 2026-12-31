// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.Map;
import java.util.function.Function;

/**
 * One physical proposal and its request-scoped manufacturing check. Its
 * producer stays parked with its own state. A negative verdict belongs to
 * this proposal only. No other source can consume its feedback or fold.
 */
final class GraphProposalReview<K> implements AutoCloseable {
    enum Producer { SOURCE, STOCK_SUPPLY, STOCK_VIEW, ACTIVATION, OPENING }

    final Producer producer;
    final GraphPlan<K> plan;
    final PlanningBudget.CandidateOrigin origin;
    final String previousFailure;
    private final Map<K, Long> requiredSeeds;
    private final boolean requireManufacture;
    private final PlanningBudget budget;
    private final PlanningBudget.CandidateObservation observation;

    private PlanVerification<K> replay;
    private ForceCraftProof<K> proof;
    private CandidateFeedback feedback;

    GraphProposalReview(Producer producer, GraphPlan<K> plan, PlanningBudget.CandidateOrigin origin,
                        Map<K, Long> requiredSeeds, boolean requireManufacture, PlanningBudget budget) {
        this.producer = producer;
        this.plan = plan;
        this.origin = origin;
        this.requiredSeeds = requiredSeeds;
        this.requireManufacture = requireManufacture;
        this.budget = budget;
        previousFailure = budget.failureDetail();
        observation = budget.observeCandidate(origin);
    }

    void begin(Function<GraphPlan<K>, PlanVerification<K>> factory) {
        budget.note("candidate", "proposed; origin=" + origin);
        long work = observation == null ? 0 : budget.threadTicks();
        long nanos = observation == null ? 0 : System.nanoTime();
        try (var costs = budget.trace(PlanningCostTrace.Origin.valueOf(origin.name()), PlanningCostTrace.Stage.VERIFY)) {
            replay = factory.apply(plan);
        } finally {
            if (observation != null) observation.visit(work, nanos);
        }
    }

    TaskState advance() {
        long work = observation == null ? 0 : budget.threadTicks();
        long nanos = observation == null ? 0 : System.nanoTime();
        try {
            if (feedback != null) return TaskState.FINISHED;
            if (proof == null) {
                if (!replay.step()) return TaskState.RUNNABLE;
                if (requireManufacture) proof = new ForceCraftProof<>(plan, replay, requiredSeeds, budget);
            }
            if (proof != null && !proof.step()) return TaskState.RUNNABLE;
            feedback = proof == null ? CandidateFeedback.ACCEPTED : proof.feedback();
            if (feedback == CandidateFeedback.ACCEPTED && replay.provesNetPrefix(plan))
                plan.markNetProductionVerified(replay);
            return TaskState.FINISHED;
        } finally {
            if (observation != null) observation.visit(work, nanos);
        }
    }

    CandidateFeedback feedback() { return feedback; }
    ForceCraftProof.Outcome reason() { return proof == null ? null : proof.outcome(); }

    // Only a completed replay is reusable. A failed iterator must be discarded.
    void releaseForRetry(boolean replayComplete) {
        if (proof != null) proof.close();
        proof = null;
        if (!replayComplete && replay != null) {
            replay.close();
            replay = null;
        }
        feedback = null;
    }

    void restartReplay() {
        replay = PlanVerification.delivery(plan, budget, requireManufacture);
    }

    PlanVerification<K> takeReceipt() {
        if (feedback != CandidateFeedback.ACCEPTED || replay == null) throw new IllegalStateException("No paid replay");
        var paid = replay;
        replay = null;
        return paid;
    }

    void finish(PlanningBudget.CandidateOutcome outcome) {
        close();
        if (observation != null) observation.finish(outcome);
        budget.note("candidate", "outcome=" + outcome + "; origin=" + origin);
    }

    @Override public void close() { releaseForRetry(false); }
}
