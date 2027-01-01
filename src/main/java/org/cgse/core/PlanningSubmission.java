// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.function.BooleanSupplier;

/**
 * Read-only progress and final delivery of one scheduled request. Polling does
 * not charge work, drive a cursor, register a callback or reserve inventory.
 * The owner must still check the current network before executing any plan.
 */
public final class PlanningSubmission<K> {
    /**
     * Elapsed monotonic nanoseconds since request construction, or -1 when
     * not observed. Verification refers to the first checked word that reaches
     * this request, including a conditional preview. First funded excludes
     * previews. Metadata and proof-only revisions do not move lastImprovement.
     * Receipt clocks measure host calls on this handle, never internal reads.
     */
    public record Timing(long firstVerifiedNanos, long firstVisibleNanos, long firstFundedNanos,
                         long lastImprovementNanos, long kernelReturnedNanos,
                         long firstReceiptNanos, long finalReceiptNanos) {}

    // Deliberately independent of PlanningBudget's injectable deadline clock.
    // No reference to the operation, model or account survives in these marks.
    static final class Clock {
        private final long started = System.nanoTime();
        private long verified = -1, visible = -1, funded = -1, improved = -1;
        private long returned = -1, received = -1, terminal = -1;

        synchronized void publish(long checked, boolean executable) {
            improved = System.nanoTime() - started;
            if (visible < 0) {
                verified = Math.max(0L, checked - started);
                visible = improved;
            }
            if (funded < 0 && executable) funded = improved;
        }

        synchronized void returned() {
            if (returned < 0) returned = System.nanoTime() - started;
        }

        synchronized void observed(boolean plan, boolean complete) {
            if (received < 0 && plan) received = System.nanoTime() - started;
            if (terminal < 0 && complete) terminal = System.nanoTime() - started;
        }

        synchronized Timing snapshot() {
            return new Timing(verified, visible, funded, improved, returned, received, terminal);
        }
    }

    private final PlanningSnapshot.Source<K> updates;
    private final CompletableFuture<GraphPlan<K>> completion;
    private final BooleanSupplier cancelled;
    private final Clock clock;

    PlanningSubmission(PlanningSnapshot.Source<K> updates, CompletableFuture<GraphPlan<K>> completion,
                       BooleanSupplier cancelled, Clock clock) {
        this.updates = updates;
        this.completion = completion;
        this.cancelled = cancelled;
        this.clock = clock;
    }

    /** Nonblocking. An explicit stop suppresses pending delivery, even while workers drain. */
    public PlanningSnapshot<K> poll() {
        var snapshot = updates.latest();
        if (!completion.isDone()) {
            if (cancelled.getAsBoolean()) return suppressed(snapshot, PlanningStatus.Stop.CANCELLED);
            if (snapshot.plan() != null) clock.observed(true, false);
            return snapshot;
        }
        try {
            join();
        } catch (CancellationException cancelled) {
            return suppressed(updates.latest(), PlanningStatus.Stop.CANCELLED);
        } catch (CompletionException failure) {
            var cause = PlanRetention.cause(failure);
            if (cause instanceof CancellationException)
                return suppressed(updates.latest(), PlanningStatus.Stop.CANCELLED);
            if (PlanRetention.severity(cause) != 0 || PlanningFailure.status(cause) == null)
                return suppressed(updates.latest(), PlanningStatus.Stop.FAILED);
        }
        return updates.latest();
    }

    private PlanningSnapshot<K> suppressed(PlanningSnapshot<K> snapshot, PlanningStatus.Stop stop) {
        return new PlanningSnapshot<>(snapshot.revision(), snapshot.requestedAmount(), null,
                PlanningStatus.stopped(stop).in(snapshot.status().model()), null, null);
    }

    /** Same terminal value and exception semantics as joining the ordinary submission. */
    public GraphPlan<K> join() {
        try {
            var plan = completion.join();
            clock.observed(plan != null, true);
            return plan;
        } catch (CompletionException failure) {
            if (PlanRetention.severity(PlanRetention.cause(failure)) == 0 && PlanningFailure.status(failure) != null) clock.observed(false, true);
            throw failure;
        }
    }

    public Timing timing() { return clock.snapshot(); }

    /** Cancel this order. Already issued partitions keep ownership until they exit. */
    public boolean cancel() { return completion.cancel(false); }
}
