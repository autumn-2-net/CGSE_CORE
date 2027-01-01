// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import static org.cgse.core.PlanningBudget.WORK_SCALE;

import java.util.concurrent.atomic.AtomicLong;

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
    private ManagementMetrics.Counter meter;
    private long controlRun;
    private int steps, startSteps;
    private final int pollSpan;
    private long pollAt;
    private int polls;
    private boolean expired;

    WorkerVisit(int limit, long nanos) {
        this.limit = limit;
        this.nanos = nanos;
        // Balance clock reads and the longest unchecked run of cheap
        // operations. The first debit and all outer admissions check time.
        pollSpan = (int) Math.sqrt(limit);
    }

    private boolean partition;
    private PlanningWave.Exchange stream;
    private AtomicLong issued, reply;

    // Children overlap in time. Their shortest unused duration is the
    // remainder of the visit, never a second debit to either work ledger.
    AtomicLong receipt() {
        if (issued == null) issued = new AtomicLong((long) limit * WORK_SCALE);
        return issued;
    }

    WorkerVisit beginPartition(PlanningBudget account, long ticks, AtomicLong reply,
                               PlanningWave.Exchange stream) {
        partition = true;
        this.stream = stream;
        carried = (long) limit * WORK_SCALE - ticks;
        this.reply = reply;
        return begin(account);
    }

    WorkerVisit begin(PlanningBudget initial) {
        if (accounts != null) throw new IllegalStateException("Overlapping worker visits");
        if (issued != null) {
            // Only completed work follows a resumed cursor. Late receipts
            // from detached suppliers cannot reduce a later slice.
            carried = Math.max(carried, (long) limit * WORK_SCALE - issued.get());
            issued = null;
            if (spent()) reset();
        }
        startSteps = steps;
        deadline = System.nanoTime() + nanos;
        expired = false;
        polls = 0;
        pollAt = (long) limit * WORK_SCALE - carried;
        link(initial.measuredWorker());
        meter = accounts.management;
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
        worker.visitStart = worker.resumeService = worker.serviceTicks();
        worker.resumePaid = worker.paidTicks();
        worker.priorAccount = accounts;
        accounts = worker;
    }

    boolean partition() { return partition; }

    boolean canTransfer() {
        return partition && remainingTicks() >= 2L * WORK_SCALE && System.nanoTime() - deadline < 0;
    }

    boolean spent() { return remainingTicks() < WORK_SCALE; }

    // Inner cursors can own a whole turn without another outer admission.
    // A real debit since begin(), including cache service on a linked account,
    // permits a wall-clock handoff. Never expire a fresh visit just because it
    // inherited debt or spent time waiting in the executor.
    boolean shouldYield() {
        long left = remainingTicks();
        if (left < WORK_SCALE || expired) return true;
        if (left == (long) limit * WORK_SCALE - carried) return false;
        if (left > pollAt && --polls > 0) return false;
        pollAt = left - (long) pollSpan * WORK_SCALE;
        polls = pollSpan;
        // New evidence needs the owner. A sibling merely returning its
        // lane is not evidence and must not truncate another cursor.
        return expired = (stream != null && stream.changed()) || System.nanoTime() - deadline >= 0;
    }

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
        // Even the shortest visit gets a first dispatch. Control-only
        // admissions have no service ticks, but must also yield here.
        return steps >= limit || spent() || steps != startSteps && System.nanoTime() - deadline >= 0;
    }
    int admissions() { return steps; }
    void admitted() { steps++; }

    void resumed(TaskState state) {
        meter.resumes++;
        boolean paid = false, served = false;
        for (var w = accounts; w != null; w = w.priorAccount) {
            long computation = w.paidTicks(), service = w.serviceTicks();
            paid |= computation != w.resumePaid;
            served |= service != w.resumeService;
            w.resumePaid = computation;
            w.resumeService = service;
        }
        if (paid || state == TaskState.FINISHED || state == TaskState.WAITING) {
            controlRun = 0;
            return;
        }
        meter.control++;
        if (!served) meter.idle++;
        if (++controlRun > 1) meter.repeated++;
        if (controlRun > meter.longest) meter.longest = controlRun;
    }

    @Override public void close() {
        // Only service paid by this request crosses a wall-clock preemption.
        // A fresh credit on each resume changes which peer is selected next.
        if (accounts == null) return;
        long grant = (long) limit * WORK_SCALE - carried;
        long service = 0;
        for (var w = accounts; w != null; w = w.priorAccount) {
            long used = w.serviceTicks() - w.visitStart;
            if (Long.compareUnsigned(used, Long.MAX_VALUE - service) > 0) {
                service = Long.MAX_VALUE;
                break;
            }
            service += used;
        }
        meter.visit(steps - startSteps, service - grant, System.nanoTime() - deadline);
        stream = null;
        meter = null;
        long remaining = Math.max(0, grant - service);
        // An empty wave cannot turn uncharged parent admissions into work.
        if (reply != null && remaining < (long) limit * WORK_SCALE - carried)
            reply.accumulateAndGet(remaining, Math::min);
        boolean complete = steps >= limit || remaining < WORK_SCALE;
        while (accounts != null) {
            var w = accounts;
            if (!complete) carried += w.serviceTicks() - w.visitStart;
            accounts = w.priorAccount;
            w.visitStart = w.resumePaid = w.resumeService = 0;
            w.priorAccount = null;
            w.visit = null;
        }
        if (complete) reset();
    }

    private void reset() {
        issued = null;
        carried = 0;
        steps = 0;
    }
}
