// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.concurrent.atomic.AtomicLong;

import static org.cgse.core.PlanningBudget.LimitSite;

/**
 * One attempt's workspace balance. Sibling attempts share the worker credits
 * and the global account, but have distinct balances, peaks and search clocks.
 * Reclamation and user callbacks are deliberately outside admission.
 */
final class WorkspaceLedger {
    final long shared;
    private final AtomicLong held = new AtomicLong(), peak = new AtomicLong();
    private PlanningWorkspaces workers;
    private PlanningMemory.Account pool;
    private boolean owner;

    WorkspaceLedger(long shared) { this.shared = shared; }

    void parallel(int width, long increment) {
        if (workers != null || peak() != 0 || held() != 0) throw new IllegalStateException("Planning workspace already in use");
        workers = new PlanningWorkspaces(shared, width, increment);
    }

    void attach(PlanningMemory memory) {
        requireFree();
        pool = memory.account();
        owner = true;
    }

    void borrow(WorkspaceLedger parent) {
        requireFree();
        pool = parent.pool;
        workers = parent.workers;
    }

    private void requireFree() {
        if (pool != null || held() != 0) throw new IllegalStateException("Planning memory already in use");
    }

    PlanningMemory.Account account() { return pool; }
    void close() { if (owner) pool.close(); }
    long held() { return held.get(); }
    long peak() { return peak.get(); }
    long limit() { return workers == null ? shared : workers.limit; }

    private long free() { return workers == null ? shared - held() : workers.available(); }

    long available() {
        long local = free();
        return pool == null ? local : Math.min(local, pool.available());
    }

    long shortage(long bytes) {
        long local = Math.max(0, bytes - free());
        return pool == null ? local : Math.max(local, pool.shortage(bytes));
    }

    /** Null means admitted. A refusal must not appear even in the peak. */
    LimitSite admit(long bytes, AlgorithmTrace.Scope trace) {
        long committed;
        if (workers != null) {
            int lane = PlanningScheduler.workerIndex();
            if (!workers.acquire(lane, bytes)) return LimitSite.OTHER;
            if (pool != null && !pool.reserve(bytes)) {
                workers.release(lane, bytes);
                return LimitSite.GLOBAL_MEMORY;
            }
            committed = held.addAndGet(bytes);
        } else if (pool != null) {
            // Serialize dual admission on this request's own account. Reserving
            // locally before the global check lets a racing success record the
            // denied amount in its peak or needlessly evict a checkpoint.
            synchronized (pool) {
                if (bytes > shared - held()) return LimitSite.OTHER;
                if (!pool.reserve(bytes)) return LimitSite.GLOBAL_MEMORY;
                committed = held.addAndGet(bytes);
            }
        } else {
            long previous;
            do {
                previous = held();
                if (bytes > shared - previous) return LimitSite.OTHER;
                committed = previous + bytes;
            } while (!held.compareAndSet(previous, committed));
        }
        peak.accumulateAndGet(committed, Math::max);
        // A sibling can release storage before a second read of held().
        if (trace != null) trace.memory(bytes, committed);
        return null;
    }

    void release(long bytes, AlgorithmTrace.Scope trace) {
        long previous;
        do {
            previous = held();
            if (bytes < 0 || bytes > previous) throw new IllegalStateException("Unbalanced planning memory reservation");
        } while (!held.compareAndSet(previous, previous - bytes));
        if (pool != null) pool.release(bytes);
        if (workers != null) workers.release(PlanningScheduler.workerIndex(), bytes);
        if (trace != null) trace.memory(-bytes, previous - bytes);
    }
}
