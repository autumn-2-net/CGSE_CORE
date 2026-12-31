// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * Forced-manufacture review of an already selected word and its flat options.
 * A funded target balance proves delivery, but not necessarily manufacture.
 * The prefix is immutable and can be published while a later option is still
 * being checked.  The review has no source search or inventory-proof authority.
 */
final class GraphDeliveryReview<K> implements AutoCloseable {
    private final GraphPlan<K> plan;
    private final K target;
    private final long amount;
    private final boolean preserve;
    private final Map<K, Long> requiredSeeds;
    private final PlanningBudget budget;
    private final Function<GraphPlan<K>, PlanVerification<K>> replay;
    private Iterator<Map.Entry<K, Long>> seeds;
    private PlanVerification<K> verification;
    private ForceCraftProof<K> proof;
    private GraphPlan<K> prefix;
    private int next;
    private String rejection;

    GraphDeliveryReview(GraphPlan<K> plan, boolean primaryApproved, K target, long amount, boolean preserve,
                        Map<K, Long> requiredSeeds, PlanningBudget budget,
                        Function<GraphPlan<K>, PlanVerification<K>> replay) {
        this.plan = plan;
        this.target = target;
        this.amount = amount;
        this.preserve = preserve;
        this.requiredSeeds = requiredSeeds;
        this.budget = budget;
        this.replay = replay;
        if (primaryApproved) {
            prefix = plan.withAlternatives(List.of());
            budget.inherit(prefix, plan);
        }
    }

    GraphPlan<K> prefix() { return prefix; }
    String rejection() { return rejection; }

    TaskState advance() {
        if (finished()) return TaskState.FINISHED;
        var subject = prefix == null ? plan : plan.alternatives().get(next);
        if (verification == null) {
            if (seeds == null) {
                if (!subject.target().equals(target) || subject.amount() != amount || subject.preserveSeeds() != preserve
                        || !subject.feasible() && subject.missingExact().isEmpty()) return reject("request_scope");
                seeds = requiredSeeds.entrySet().iterator();
            }
            while (seeds.hasNext()) {
                budget.check();
                var seed = seeds.next();
                if (subject.seeds().getOrDefault(seed.getKey(), 0L) < seed.getValue()) return reject("mandatory_seed");
                if (seeds.hasNext() && !budget.continueTurn()) return TaskState.RUNNABLE;
            }
            verification = replay.apply(subject.fundedForVerification());
        }
        if (proof == null) {
            try {
                if (!verification.step()) return TaskState.RUNNABLE;
            } catch (IllegalArgumentException invalid) {
                if (prefix == null) throw invalid;
                return reject("physical_verification");
            }
            proof = new ForceCraftProof<>(subject, verification, requiredSeeds, budget);
        }
        if (!proof.step()) return TaskState.RUNNABLE;
        if (!proof.proved()) return reject(proof.outcome().toString());
        if (verification.verifiedDelta(target).compareTo(BigInteger.valueOf(amount)) >= 0)
            subject.markNetProductionVerified(verification);

        var flat = subject.withAlternatives(List.of());
        budget.inherit(flat, subject);
        if (prefix == null) prefix = flat;
        else {
            prefix = prefix.withAlternatives(ReceiptOptions.copy(prefix.alternatives()).append(flat));
            budget.inherit(prefix, plan);
            next++;
        }
        releaseSubject();
        return finished() ? TaskState.FINISHED : TaskState.RUNNABLE;
    }

    private boolean finished() {
        return rejection != null || prefix != null && next == plan.alternatives().size();
    }

    private TaskState reject(String reason) {
        if (prefix == null) rejection = reason;
        else next++;
        releaseSubject();
        budget.note("force_craft", (prefix == null ? "final_refill_rejected; reason=" : "alternative_rejected; reason=") + reason);
        return finished() ? TaskState.FINISHED : TaskState.RUNNABLE;
    }

    private void releaseSubject() {
        if (proof != null) proof.close();
        if (verification != null) verification.close();
        proof = null;
        verification = null;
        seeds = null;
    }

    @Override
    public void close() { releaseSubject(); }
}
