// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.Map;
import java.util.Set;

/** Restore and replay only the filtered bindings of the oriented transfer word.
 * A declined hint cannot reject other bindings or prove a shortage. */
final class AcyclicFlowReview<K> implements AutoCloseable {
    private final PlanningBudget budget;
    private final AllocationSearch.Candidate<K> assembly;
    private final Map<K, BigInteger> quoted;
    private final RefillWitnessCheck<K> replay;
    private PlanningTelemetry.Observation observation;
    private boolean assembled;

    AcyclicFlowReview(AcyclicUnitFlow.Hint<K> hint, GraphCompiler<K> compiler, CapturedBounds.Order<K> order,
                      boolean preserve, PlanningBudget budget, long started) {
        if (compiler.mode() != GraphMode.ACYCLIC) throw new IllegalArgumentException("Expected a filtered catalog");
        this.budget = budget;
        quoted = hint.missing();
        replay = new RefillWitnessCheck<>(compiler, order.stock(), order.external(), order.required(), Set.of(), order.force(), budget);
        assembly = new AllocationSearch.Candidate<>(hint.witness(), hint.bindings(), order.target(), order.amount(),
                order.stock(), order.required(), order.external(), preserve, order.force(), true, budget, started, GraphMode.ACYCLIC);
    }

    TaskState advance() {
        if (!assembled) {
            if (!assembly.step()) return TaskState.RUNNABLE;
            var plan = assembly.plan;
            if (plan == null || !plan.missingExact().equals(quoted)) return TaskState.FINISHED;
            // A funded preview cannot set the original-stock receipt time.
            if (plan.status().executable()) observation = budget.observeCandidate(PlanningBudget.CandidateOrigin.ALLOCATION);
            assembled = true;
        }
        long work = observation == null ? 0 : budget.threadTicks();
        long nanos = observation == null ? 0 : System.nanoTime();
        try (var cost = budget.trace(PlanningCostTrace.Origin.ALLOCATION, PlanningCostTrace.Stage.VERIFY)) {
            if (!replay.step(assembly.plan)) return TaskState.RUNNABLE;
        } finally {
            if (observation != null) observation.visit(work, nanos);
        }
        if (observation != null) {
            observation.finish(replay.accepted() ? PlanningBudget.CandidateOutcome.ACCEPTED :
                    PlanningBudget.CandidateOutcome.REJECTED);
            observation = null;
        }
        return TaskState.FINISHED;
    }

    GraphPlan<K> accepted() { return assembled && replay.accepted() ? assembly.plan : null; }

    @Override public void close() {
        if (observation != null) observation.finish(PlanningBudget.CandidateOutcome.INCONCLUSIVE);
        observation = null;
        replay.reset();
        assembly.close();
    }
}
