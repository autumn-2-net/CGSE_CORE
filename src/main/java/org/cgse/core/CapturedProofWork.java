// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import static org.cgse.core.CapturedProof.*;

/**
 * Continues certification of a frozen word or a stock-only question.
 * Admission independently replays the input against the caller's order.
 * The subsequent search has its own account, one driver and any number of
 * readers. A saved certificate preserves checked progress, not solver cursors.
 */
public final class CapturedProofWork implements PlanningScheduler.Cursor<Certificate>, AutoCloseable {
    static final String ENVELOPE = "capture.envelope";
    private final PlanningBudget account;
    private final Evidence initial;
    private volatile Certificate latest;
    private CapturedCertification<Integer> search;
    private CapturedBounds.Facts<Integer> published;
    private TaskGroup envelope;

    /** Start from the independently captured order, without an incumbent. */
    public CapturedProofWork(Target target, PlanningBudget account, long replayWork, long replayBytes) {
        this(target, new Certificate(target.snapshot(), target.request(),
                new CapturedCatalog.Coverage(0, List.of(), false), null,
                new Evidence(target.mode(), null, Map.of(), Set.of(), List.of())), account, replayWork, replayBytes);
    }

    /** Continue from CGD evidence, including an earlier interrupted run. */
    public CapturedProofWork(Target target, Certificate prior, PlanningBudget account, long replayWork, long replayBytes) {
        this.account = Objects.requireNonNull(account);
        var input = admit(target, prior, new Guard(replayWork, replayBytes));
        latest = input.proof();
        initial = latest.evidence();
        if (CapturedEnvelope.outstanding(latest, input.accounted())) search = CapturedCertification.resume(input, account);
    }

    public Certificate latest() { return latest; }

    @Override public PlanningBudget activeBudget() { return account; }

    @Override public TaskTransition resume(PlanningScheduler.Slice slice) {
        if (slice == null) {
            while (!step()) { /* Direct proof API drives its own continuation. */ }
            return TaskTransition.FINISHED;
        }
        if (!slice.nextUncharged()) return TaskTransition.YIELDED;
        return step() ? TaskTransition.FINISHED : TaskTransition.RUNNABLE;
    }

    public boolean step() {
        if (search == null && envelope == null) {
            account.checkCancellation();
            return true;
        }
        try (var ignored = envelope == null ? account.algorithm("capture.certify") : null) {
            if (envelope != null) {
                if (envelope.step() != TaskState.FINISHED) return false;
                close();
                return true;
            }
            // Even a zero-charge transition can publish a completed claim.
            account.checkpoint();
            boolean complete = search.step();
            var facts = search.paid();
            var before = latest;
            if (facts != published && (!before.evidence().claims().containsAll(facts.claims()) ||
                    !facts.prices().isEmpty())) {
                published = facts;
                var prices = new LinkedHashSet<>(initial.valuations());
                for (var price : facts.prices())
                    prices.add(new Valuation(price.keys(), price.gross(), price.activation()));
                var counts = new ArrayList<>(initial.projections());
                counts.addAll(facts.projections());
                if (prices.size() != before.evidence().valuations().size() ||
                        !facts.claims().equals(before.evidence().claims()))
                    latest = new Certificate(before.snapshot(), before.request(), before.coverage(), before.witness(),
                            new Evidence(GraphMode.FULL, initial.conditional(), initial.bill(), facts.claims(),
                                    List.copyOf(prices), counts, initial.envelopes()));
            }
            if (!complete) return false;
            // Start inductive closure only after all cheaper claim
            // prefixes are visible, and give it the remaining account.
            Set<Integer> protectedKeys = search.startupKeys();
            search.close();
            search = null;
            if (!account.algorithmEnabled(ENVELOPE) ||
                    !CapturedEnvelope.outstanding(latest, protectedKeys != null)) return true;
            envelope = new TaskGroup(account, this);
            envelope.add(ENVELOPE, new TaskGroup.Task() {
                private CapturedEnvelope.Search closure;

                @Override public TaskState step(TaskGroup.Cursor cursor) {
                    if (closure == null) closure = new CapturedEnvelope.Search(latest, account, protectedKeys);
                    if (!closure.step()) return TaskState.YIELDED;
                    if (closure.result() != null) {
                        latest = closure.result();
                        account.algorithmEvent(AlgorithmEvent.PROOF);
                    }
                    return TaskState.FINISHED;
                }

                @Override public void close() {
                    if (closure != null) closure.close();
                }
            });
            return false;
        } catch (RuntimeException | Error stop) {
            close();
            throw stop;
        }
    }

    @Override public Certificate result() { return latest; }

    @Override public Certificate limited(PlanningBudget.Exhausted stop) {
        close();
        account.checkCancellation();
        return latest;
    }

    @Override public void close() {
        if (envelope != null) envelope.close();
        envelope = null;
        var pending = search;
        search = null;
        if (pending != null) pending.close();
    }
}
