// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.List;

/**
 * One immutable incumbent and an independent original-quantity proof. Producers
 * commit only after the physical, binding, funding and startup checks of their
 * own domain. A forwarded event cannot call client code or mutate a work queue.
 *
 * Reads are a single volatile load. Rare writes are serialized from child to
 * parent only. No parent references a child or a live continuation. Parallel
 * workers may offer evidence, only the owning comparator selects improvements.
 */
final class PlanChannel<K> {
    enum Scope { EXACT, SUBSET, DELIVERY_ONLY }

    private volatile PlanningSnapshot<K> head;
    private PlanChannel<K> parent;
    private Scope scope;
    // A token rather than the source channel, so finished producers can retire.
    private final Object token = new Object();
    private Object author;
    private boolean retired;

    PlanChannel(long amount) {
        head = new PlanningSnapshot<>(0, amount, null, false);
    }

    PlanningSnapshot<K> latest() { return head; }

    /** Attach at creation or at a checked transfer of the same search. */
    synchronized void forward(PlanChannel<K> owner, Scope domain) {
        if (parent == owner && scope == domain) return;
        if (owner == null || owner == this || domain == null ||
                parent != null && (parent != owner || scope != Scope.DELIVERY_ONLY))
            throw new IllegalStateException("Conflicting publication owner");
        parent = owner;
        scope = domain;
        if (head.revision() != 0) relay();
    }

    private void relay() {
        var plan = head.plan();
        if (scope == Scope.DELIVERY_ONLY && (plan == null || !plan.feasible())) return;
        boolean exact = scope == Scope.EXACT;
        boolean proof = exact && head.originalInfeasible() && head.requestedAmount() == parent.head.requestedAmount();
        parent.commit(plan, proof, exact, token, true);
    }

    void proveOriginal() { commit(null, true, true, token, false); }

    /** The physical word alone pays for neither its options nor its optimality. */
    void witness(GraphPlan<K> plan, boolean completeDomain) {
        if (!PlanRetention.usable(plan)) return;
        if (!plan.alternatives().isEmpty()) plan = plan.withAlternatives(List.of());
        var status = plan.feasible() ? PlanRetention.interruptedStatus(plan) : GraphPlan.Result.INCOMPLETE_MODEL;
        if (completeDomain && status != plan.result())
            plan = plan.reportedInDomain(status, plan.searchNodes(), plan.planningNanos());
        commit(plan, false, completeDomain, token, false);
    }

    /** An owner has chosen a new physical primary in a restricted domain.
     * The choice cannot attest to an option list or close original inventory. */
    void selectPrimary(GraphPlan<K> plan) {
        if (!PlanRetention.usable(plan)) return;
        if (!plan.alternatives().isEmpty()) plan = plan.withAlternatives(List.of());
        selectArchive(plan, false);
    }

    /** The owner has committed this frontier, including every sibling shown.
     * Never call for a list of proposals that still require verification. */
    void selectArchive(GraphPlan<K> plan, boolean completeDomain) {
        if (PlanRetention.usable(plan)) commit(plan, false, completeDomain, token, true);
    }

    void select(GraphPlan<K> plan) { selectArchive(plan, true); }

    /** Join the owner's final judgement with any stronger physical evidence.
     * The terminal API and the last event return the same immutable plan. */
    synchronized GraphPlan<K> settle(GraphPlan<K> plan) {
        select(plan);
        retired = true;
        var paid = head.plan();
        return paid != null ? paid : plan;
    }

    /** Close incoming edges even when cancelled. The owner can still attach
     * display metadata to an already accepted final program. */
    synchronized void retire() { retired = true; }

    private synchronized void commit(GraphPlan<K> candidate, boolean proof, boolean exact,
                                     Object source, boolean selected) {
        if (retired && source != token) return;
        var old = head;
        var previous = old.plan();
        boolean blocked = proof || old.originalInfeasible();
        var next = previous;
        if (candidate != null && candidate != previous) {
            long amount = old.requestedAmount();
            if (candidate.amount() > amount) throw new IllegalStateException("Wrong publication amount");
            boolean partial = candidate.amount() < amount;
            // A smaller order may supply a delivery. Its bill or negative
            // conclusion says nothing about fulfilling the original request.
            boolean replace = selected && (source == token || source == author);
            if ((!partial || candidate.feasible()) &&
                    (replace ? retain(candidate) == candidate :
                            PlanRetention.interrupted(previous, candidate) == candidate)) {
                next = exact && (!partial || selected && source == token) ?
                        candidate : candidate.restrictedChoice();
                if (!exact && !candidate.alternatives().isEmpty())
                    next = next.withAlternatives(candidate.alternatives().stream().map(GraphPlan::restrictedChoice).toList());
                // A metadata-only replacement cannot erase a certificate
                // established here for the exact same inventory and program.
                if (previous != null && previous.target() == next.target() &&
                        PlanRetention.strongerSeedEvidence(previous, next) && PlanRetention.sameWitness(previous, next))
                    next = next.withSeedOptimality(previous.seedOptimality());
            }
        }
        if (previous == next && old.originalInfeasible() == blocked) return;
        if (blocked && next != null && next.feasible() && next.amount() == old.requestedAmount())
            throw new Conflict();
        if (previous != next) author = source;
        head = new PlanningSnapshot<>(old.revision() + 1, old.requestedAmount(), next, blocked);
        if (parent != null) relay();
    }

    GraphPlan<K> retain(GraphPlan<K> terminal) {
        var paid = head.plan();
        if (paid == null) return terminal;
        if (!PlanRetention.usable(terminal) || paid.feasible() &&
                (!terminal.feasible() || terminal.amount() < paid.amount())) return paid;
        return terminal;
    }

    static final class Conflict extends IllegalStateException {
        Conflict() { super("Conflicting inventory evidence"); }
    }
}
