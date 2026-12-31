// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import static org.cgse.core.PlanningBudget.WORK_SCALE;

/**
 * One logical FIFO slice, possibly dispatched several times. Switching
 * accounts keeps service, never search work or resource limits. Only
 * integer service deltas survive a suspension, never a worker mark.
 */
final class WorkerVisit implements AutoCloseable {
    private final int limit;
    private final long nanos;
    private long deadline, carried;
    private WorkerWork accounts;
    private int steps, startSteps;

    WorkerVisit(int limit, long nanos) {
        this.limit = limit;
        this.nanos = nanos;
    }

    private boolean partition;

    WorkerVisit beginPartition(PlanningBudget account, long ticks) {
        partition = true;
        // A submitted supplier always owes its first transition. Further
        // continuations and steals inherit only the sender's unused service.
        carried = (long) limit * WORK_SCALE - Math.max(WORK_SCALE, ticks);
        return begin(account);
    }

    WorkerVisit begin(PlanningBudget initial) {
        if (accounts != null) throw new IllegalStateException("Overlapping worker visits");
        startSteps = steps;
        deadline = System.nanoTime() + nanos;
        link(initial.measuredWorker());
        return this;
    }

    void attach(PlanningBudget budget) {
        if (accounts == null || accounts.thread != Thread.currentThread())
            throw new IllegalStateException("Changing account outside a scheduler visit");
        link(budget.measuredWorker());
    }

    private void link(WorkerWork worker) {
        if (worker.visit == this) return;
        if (worker.visit != null) throw new IllegalStateException("Nested scheduler visit");
        worker.visit = this;
        worker.visitStart = worker.serviceTicks();
        worker.priorAccount = accounts;
        accounts = worker;
    }

    boolean partition() { return partition; }

    boolean canTransfer() {
        return partition && remainingTicks() >= 2L * WORK_SCALE && System.nanoTime() - deadline < 0;
    }

    boolean spent() { return remainingTicks() < WORK_SCALE; }

    // Forward a duration, never a reference to this worker's mutable clocks.
    // Admissions and paid work constrain the same slice and do not add up.
    long donationTicks() {
        return Math.min((long) (limit - steps) * WORK_SCALE, remainingTicks());
    }

    private long remainingTicks() {
        long remaining = (long) limit * WORK_SCALE - carried;
        for (var w = accounts; w != null; w = w.priorAccount) {
            long used = w.serviceTicks() - w.visitStart;
            if (Long.compareUnsigned(used, remaining) > 0) return 0;
            remaining -= used;
        }
        return remaining;
    }

    boolean finished() {
        // Wall time gates outer dispatches, not the search trajectory
        // inside a ticket. Even the shortest visit gets a first dispatch.
        return steps >= limit || spent() || steps != startSteps && System.nanoTime() - deadline >= 0;
    }
    int admissions() { return steps; }
    void admitted() { steps++; }

    @Override public void close() {
        // Only service paid by this request crosses a wall-clock preemption.
        // A fresh credit on each resume changes which peer is selected next.
        boolean complete = steps >= limit || spent();
        while (accounts != null) {
            var w = accounts;
            if (!complete) carried += w.serviceTicks() - w.visitStart;
            accounts = w.priorAccount;
            w.visitStart = 0;
            w.priorAccount = null;
            w.visit = null;
        }
        if (complete) {
            carried = 0;
            steps = 0;
        }
    }
}
