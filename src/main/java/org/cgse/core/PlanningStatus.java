// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.util.Objects;

/**
 * Independent observations for one order. Proof concerns the requested amount on
 * original stock. Quantity/seed objectives have their own certificates on GraphPlan.
 * Model describes the input scope, not how many assignments have been enumerated.
 * A completed invocation may have no plan and no conclusion.
 */
public record PlanningStatus(Run run, Stop stop, Plan plan, Proof proof, Model model) {
    public enum Run { RUNNING, FINISHED }

    public enum Stop {
        NONE, COMPLETED, CANCELLED, CLOSED, FAILED,
        TIMEOUT, SEARCH_LIMIT, MEMORY_LIMIT, GRAPH_LIMIT, QUEUE_LIMIT,
        AMOUNT_LIMIT, UNSUPPORTED_PATTERN_SEMANTICS;

        public boolean resourceLimit() {
            return switch (this) {
                case TIMEOUT, SEARCH_LIMIT, MEMORY_LIMIT, GRAPH_LIMIT, QUEUE_LIMIT -> true;
                default -> false;
            };
        }
    }

    public enum Plan { NONE, FUNDED, PARTIAL, REFILL, SEED_REFILL }
    public enum Proof { OPEN, FEASIBLE, INFEASIBLE }
    public enum Model { UNASSESSED, COMPLETE, INCOMPLETE, RESTRICTED }

    public PlanningStatus {
        Objects.requireNonNull(run);
        Objects.requireNonNull(stop);
        Objects.requireNonNull(plan);
        Objects.requireNonNull(proof);
        Objects.requireNonNull(model);
        if ((run == Run.RUNNING) != (stop == Stop.NONE))
            throw new IllegalArgumentException("Terminal reason and lifecycle disagree");
        if ((plan == Plan.FUNDED) != (proof == Proof.FEASIBLE))
            throw new IllegalArgumentException("Full delivery and original-stock evidence disagree");
        if (proof == Proof.INFEASIBLE && model != Model.COMPLETE)
            throw new IllegalArgumentException("Original-stock proof requires the complete model");
    }

    public static PlanningStatus funded() {
        return new PlanningStatus(Run.FINISHED, Stop.COMPLETED, Plan.FUNDED, Proof.FEASIBLE, Model.COMPLETE);
    }

    public static PlanningStatus refill(boolean seed) {
        return new PlanningStatus(Run.FINISHED, Stop.COMPLETED, seed ? Plan.SEED_REFILL : Plan.REFILL,
                Proof.OPEN, Model.COMPLETE);
    }

    public static PlanningStatus unresolved(Model model) {
        return new PlanningStatus(Run.FINISHED, Stop.COMPLETED, Plan.NONE, Proof.OPEN, model);
    }

    public static PlanningStatus infeasible() {
        return new PlanningStatus(Run.FINISHED, Stop.COMPLETED, Plan.NONE, Proof.INFEASIBLE, Model.COMPLETE);
    }

    public static PlanningStatus stopped(Stop stop) {
        return new PlanningStatus(Run.FINISHED, stop, Plan.NONE, Proof.OPEN, Model.UNASSESSED);
    }

    public boolean executable() { return plan == Plan.FUNDED || plan == Plan.PARTIAL; }
    public boolean preview() { return plan == Plan.REFILL || plan == Plan.SEED_REFILL; }
    public boolean conditionalPreview() { return preview() && proof == Proof.OPEN; }
    public boolean unresolved() { return plan == Plan.NONE && proof == Proof.OPEN && stop == Stop.COMPLETED; }
    public boolean originalInfeasible() { return proof == Proof.INFEASIBLE; }

    PlanningStatus withRun(Stop reason) {
        return stop == reason ? this : new PlanningStatus(reason == Stop.NONE ? Run.RUNNING : Run.FINISHED,
                reason, plan, proof, model);
    }

    /** Cross a domain boundary. A restricted proof is never lifted by changing the label. */
    PlanningStatus in(Model scope) {
        if (model == scope) return this;
        return new PlanningStatus(run, stop, plan, originalInfeasible() ? Proof.OPEN : proof, scope);
    }

    PlanningStatus conditional() {
        return !originalInfeasible() ? this : new PlanningStatus(run, stop, plan, Proof.OPEN, model);
    }

    /** Only an owner of full-domain evidence may call this. */
    PlanningStatus proven() {
        if (plan == Plan.FUNDED) throw new PlanChannel.Conflict();
        return originalInfeasible() ? this : new PlanningStatus(run, stop, plan, Proof.INFEASIBLE, Model.COMPLETE);
    }

    PlanningStatus partial() {
        if (!executable()) throw new IllegalArgumentException("Unfunded partial delivery");
        return new PlanningStatus(run, stop, Plan.PARTIAL, Proof.OPEN, model);
    }
}
