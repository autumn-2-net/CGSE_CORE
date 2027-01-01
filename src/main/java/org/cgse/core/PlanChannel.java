// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.lang.ref.WeakReference;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/**
 * One immutable incumbent and an independent original-quantity proof. Producers
 * commit only after the physical, binding, funding and startup checks of their
 * own domain. A forwarded event cannot call client code or mutate a work queue.
 *
 * Reads are a single volatile load. Rare writes are serialized from child to
 * parent only. No parent references a child or a live continuation. Parallel
 * workers may offer evidence, only the owning comparator selects improvements.
 */
final class PlanChannel<K> implements PlanningSnapshot.Source<K> {
    enum Scope { EXACT, SUBSET, DELIVERY_ONLY }

    private volatile PlanningSnapshot<K> head;
    private final PlanningSubmission.Clock clock;
    private long verifiedAt;
    private PlanChannel<K> parent;
    private Scope scope;
    // A token rather than the source channel, so finished producers can retire.
    private final Object token;
    private Object author;
    private boolean retired;
    // Non-null only during the synchronized owner hand-off. A simultaneous
    // change of incumbent and lifecycle is one publication, never two.
    private PlanningStatus settling;
    private PlanningStatus.Model input;

    synchronized void input(PlanningStatus.Model model) {
        if (head.revision() != 0) throw new IllegalStateException("Input already published");
        input = model;
        head = new PlanningSnapshot<>(0, head.requestedAmount(), null, head.status().in(model), null, null);
    }

    synchronized void abort(Throwable failure) {
        var reason = failure instanceof java.util.concurrent.CancellationException ?
                PlanningStatus.Stop.CANCELLED : PlanningStatus.Stop.FAILED;
        finish(head.status().withRun(reason));
    }
    private CapturedProof.Subject<K> capture;
    // A host may retain the read-only channel well beyond job disposal.
    // Provenance must not keep workers, memory accounts or a clock alive.
    private static final class TraceLink extends WeakReference<PlanningBudget> {
        // A root can receive results from several independent attempt accounts.
        private static final AtomicLong sequence = new AtomicLong();
        final long id = sequence.incrementAndGet();

        TraceLink(PlanningBudget owner) { super(owner); }
    }

    private final TraceLink tracing;
    private WeakReference<PlanningBudget> producer;

    synchronized void capture(CapturedProof.Subject<K> subject) {
        if (head.revision() != 0) throw new IllegalStateException("Capture already published");
        capture = subject;
    }

    void publish(CapturedCatalog.Result<K> result, CapturedBounds.Facts<K> facts) {
        var word = result.plan();
        boolean blocked = facts.has(CapturedProof.Claim.ORIGINAL_INFEASIBLE);
        var evidence = capture == null ? null : new CapturedProof.Receipt<>(capture, result, facts);
        commit(PlanRetention.usable(word) ? word : null, blocked, true, token, true, evidence,
                blocked && evidence != null && head.originalReceipt() == null ? evidence.inventory() : null, System.nanoTime(), tracing);
    }

    PlanChannel(long amount) {
        this(amount, null);
    }

    PlanChannel(long amount, PlanningBudget budget) {
        this(amount, budget, null);
    }

    PlanChannel(long amount, PlanningBudget budget, PlanningSubmission.Clock clock) {
        this.clock = clock;
        tracing = budget != null && budget.tracingAlgorithms() ? new TraceLink(budget) : null;
        token = tracing != null ? tracing : new Object();
        head = new PlanningSnapshot<>(0, amount, null,
                PlanningStatus.unresolved(PlanningStatus.Model.UNASSESSED).withRun(PlanningStatus.Stop.NONE), null, null);
    }

    @Override
    public PlanningSnapshot<K> latest() { return head; }

    @Override
    public long channelId() { return tracing == null ? 0 : tracing.id; }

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
        if (scope == Scope.DELIVERY_ONLY && (plan == null || !plan.status().executable())) return;
        boolean exact = scope == Scope.EXACT;
        boolean proof = exact && head.status().originalInfeasible() && head.requestedAmount() == parent.head.requestedAmount();
        var receipt = head.receipt();
        if (!exact && receipt != null && (receipt.mode() != GraphMode.ACYCLIC || !receipt.claims().isEmpty()))
            receipt = null;
        parent.commit(plan, proof, exact, token, true, receipt, proof ? head.originalReceipt() : null,
                verifiedAt, producer == null ? tracing : producer);
    }

    void proveOriginal() { commit(null, true, true, token, false); }

    /** The physical word alone pays for neither its options nor its optimality. */
    void witness(GraphPlan<K> plan, boolean completeDomain) {
        offer(plan, completeDomain, false);
    }

    /** Same verification as a witness. Only the owning comparator can replace
     * an equal-quantity incumbent. Keep its already approved sibling archive. */
    synchronized void improve(GraphPlan<K> plan, boolean completeDomain) {
        offer(plan, completeDomain, true);
    }

    private void offer(GraphPlan<K> plan, boolean completeDomain, boolean chosen) {
        if (!PlanRetention.usable(plan)) return;
        GraphPlan<K> original = plan;
        if (!plan.alternatives().isEmpty()) plan = plan.withAlternatives(List.of());
        var snapshot = head;
        if (completeDomain && !plan.status().executable() && !snapshot.status().originalInfeasible())
            plan = plan.withStatus(plan.status().conditional());
        var old = snapshot.plan();
        if (chosen && old != null && !old.alternatives().isEmpty() &&
                PlanRetention.sameWitness(old, plan))
            plan = plan.withAlternatives(old.alternatives());
        if (plan != original && tracing != null) {
            var budget = tracing.get();
            if (budget != null) budget.inherit(plan, original);
        }
        commit(plan, false, completeDomain, token, chosen);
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
    synchronized GraphPlan<K> settle(GraphPlan<K> plan, PlanningStatus.Stop stop, PlanningStatus.Model model) {
        if (!retired) {
            // The solver owns the exit, even if a different worker supplied the word.
            if (stop == null) stop = plan.status().stop();
            if (stop == PlanningStatus.Stop.NONE) stop = PlanningStatus.Stop.COMPLETED;
            settling = plan.status().in(model).withRun(stop);
            try {
                if (plan != head.plan()) select(plan);
                finish(settling);
            } finally {
                settling = null;
            }
        }
        return head.plan() != null ? head.plan() : plan.withStatus(head.status());
    }

    synchronized void finish(PlanningStatus terminal) {
        retired = true;
        var old = head;
        var word = old.plan();
        var state = word == null ? terminal : word.status().in(terminal.model()).withRun(terminal.stop());
        if (old.status().originalInfeasible() || terminal.originalInfeasible()) state = state.proven();
        if (state.equals(old.status())) return;
        if (word != null) word = stamped(word, state);
        head = new PlanningSnapshot<>(old.revision() + 1, old.requestedAmount(), word, state,
                old.receipt(), old.originalReceipt());
    }

    synchronized void retire() {
        if (head.status().run() == PlanningStatus.Run.RUNNING)
            finish(head.status().withRun(PlanningStatus.Stop.CLOSED));
    }

    private GraphPlan<K> stamped(GraphPlan<K> word, PlanningStatus state) {
        var answer = word.withStatus(state);
        if (word != answer && tracing != null) {
            var budget = tracing.get();
            if (budget != null) budget.inherit(answer, word);
        }
        return answer;
    }

    private void commit(GraphPlan<K> candidate, boolean proof, boolean exact, Object source, boolean selected) {
        commit(candidate, proof, exact, source, selected, null, null, System.nanoTime(), tracing);
    }

    // Both receipts attest to this same immutable witness. Retain one
    // independently replayable certificate, never a union of claim flags
    // whose cuts or binding catalogues might come from different proofs.
    private CapturedProof.Receipt<K> retainCertificate(CapturedProof.Receipt<K> current, CapturedProof.Receipt<K> offer) {
        if (current == null) return offer;
        if (current.mode() != offer.mode()) return current.mode() == GraphMode.FULL ? current : offer;
        return offer.claims().containsAll(current.claims()) ? offer : current;
    }

    private synchronized void commit(GraphPlan<K> candidate, boolean proof, boolean exact, Object source, boolean selected,
                                     CapturedProof.Receipt<K> offered, CapturedProof.Receipt<K> original,
                                     long checked, WeakReference<PlanningBudget> issuer) {
        if (retired) return;
        var old = head;
        var previous = old.plan();
        boolean blocked = proof || old.status().originalInfeasible();
        var next = previous;
        boolean adopted = false;
        if (candidate != null && candidate != previous) {
            long amount = old.requestedAmount();
            if (candidate.amount() > amount) throw new IllegalStateException("Wrong publication amount");
            boolean partial = candidate.amount() < amount;
            // A smaller order may supply a delivery. Its bill or negative
            // conclusion says nothing about fulfilling the original request.
            boolean replace = selected && (source == token || source == author);
            if ((!partial || candidate.status().executable()) &&
                    (replace ? retain(candidate) == candidate :
                            PlanRetention.interrupted(previous, candidate) == candidate)) {
                // Quantity and seed optimality have different subjects.
                // An exact smaller order proves its own seed bounds only.
                if (!exact) next = candidate.restrictedArchive();
                else if (partial) next = candidate.withStatus(candidate.status().partial());
                else next = candidate;
                next = PlanRetention.join(next, previous);
                adopted = true;
            } else if (exact && !partial && previous != null) {
                // A second worker can contribute a bound without taking over
                // the incumbent or changing who selects its improvements.
                next = PlanRetention.join(previous, candidate);
            }
        }
        var shortage = old.originalReceipt() != null ? old.originalReceipt() : original;
        var receipt = old.receipt();
        if (receipt != null && !receipt.matches(next)) receipt = null;
        // A concrete subproblem can belong to a larger symbolic request.
        // Encode against the owner's model, never an inner binding list.
        if (capture != null && offered != null && offered.fixed() &&
                offered.mode() == capture.mode() && offered.amount() == old.requestedAmount()) offered = null;
        if (offered != null && offered.matches(next)) receipt = retainCertificate(receipt, offered);
        if (capture != null && next != null && next.amount() == old.requestedAmount() &&
                (receipt == null || original != null && offered != receipt && !next.status().executable()))
            receipt = retainCertificate(receipt, CapturedProof.Receipt.live(capture, next, shortage));
        if (previous == next && old.status().originalInfeasible() == blocked &&
                receipt == old.receipt() && shortage == old.originalReceipt()) return;
        if (blocked && next != null && next.status().executable() && next.amount() == old.requestedAmount())
            throw new Conflict();
        if (adopted) author = source;
        // The root may outlive a solve account. Preserve which independent
        // attempt actually supplied the result along the publication chain.
        boolean changed = adopted && !PlanRetention.sameWitness(previous, next);
        if (changed) producer = issuer;
        var account = producer == null ? tracing : producer;
        var budget = account == null ? null : account.get();
        if (budget != null && next != null && previous != next) {
            budget.inherit(next, adopted ? candidate : previous);
            if (budget.sourceOf(next) == null && PlanRetention.sameWitness(previous, next)) budget.inherit(next, previous);
            if (budget.sourceOf(next) == null) budget.attribute(next, budget.currentAlgorithmName());
        }
        var state = next == null ? old.status() : next.status().conditional();
        if (next != null && next.amount() < old.requestedAmount()) state = state.partial();
        if (settling != null) state = state.in(settling.model()).withRun(settling.stop());
        else {
            if (input != null) state = state.in(input);
            state = state.withRun(PlanningStatus.Stop.NONE);
        }
        if (blocked) state = state.proven();
        if (state.equals(old.status()) && receipt == old.receipt() && shortage == old.originalReceipt()
                && next != null && next.samePublication(previous) && (source != token ||
                next.searchNodes() == previous.searchNodes() && next.planningNanos() == previous.planningNanos())) return;
        if (next != null) next = stamped(next, state);
        var publication = new PlanningSnapshot<>(old.revision() + 1, old.requestedAmount(), next, state, receipt, shortage);
        if (changed) {
            verifiedAt = checked;
            if (clock != null) clock.publish(verifiedAt, next.status().executable());
        }
        head = publication;
        if (parent != null) {
            // A child's lifecycle and cost belong only to that child. Avoid
            // waking a parent just to stamp the same receipt a second time.
            if (settling == null || next == null || !next.samePublication(previous) ||
                    receipt != old.receipt() || shortage != old.originalReceipt() ||
                    blocked != old.status().originalInfeasible()) relay();
        } else if (budget != null) budget.publication(channelId(), head, changed, !old.status().originalInfeasible() && blocked);
    }

    GraphPlan<K> retain(GraphPlan<K> terminal) {
        var paid = head.plan();
        if (paid == null) return terminal;
        if (!PlanRetention.usable(terminal) || paid.status().executable() &&
                (!terminal.status().executable() || terminal.amount() < paid.amount())) return paid;
        return terminal;
    }

    static final class Conflict extends IllegalStateException {
        Conflict() { super("Conflicting inventory evidence"); }
    }
}
