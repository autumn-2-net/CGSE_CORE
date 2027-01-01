// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import static org.cgse.core.PlanningBudget.WORK_SCALE;

import java.util.concurrent.ConcurrentHashMap;

import org.cgse.core.PlanningBudget.Parked;
import org.cgse.core.PlanningBudget.Retained;
import org.cgse.core.PlanningBudget.WorkScope;

/** Worker-local clocks and synchronous borrows. The request owns their lifetime. */
final class WorkerWork {
    final Thread thread;
    // Keep attempted costs for diagnostic receipts. Rejected operations
    // perform no computation and cannot spend a turn on either clock.
    long searchTicks, compilationTicks, refusedTicks;
    long annotations, auxiliaryTicks, relayTicks;

    void advance(long ticks, boolean compilation, boolean refused) {
        if (compilation) compilationTicks += ticks;
        else searchTicks += ticks;
        if (refused) refusedTicks += ticks;
    }

    WorkScope scope;
    AnytimeQueue.Turn turn;
    AlgorithmRequests.Job<?> request;
    AnytimeQueue.Turn requestTurn;
    AlgorithmTrace.Scope algorithm;
    WorkerVisit visit;
    WorkerWork priorAccount;
    long visitStart, resumePaid, resumeService;
    final ManagementMetrics.Counter management = new ManagementMetrics.Counter();

    long paidTicks() { return searchTicks + compilationTicks - refusedTicks; }

    long auxiliaryServiceTicks() { return annotations * WORK_SCALE + auxiliaryTicks; }

    long turnTicks() { return paidTicks() + auxiliaryServiceTicks(); }

    long serviceTicks() { return turnTicks() + relayTicks; }

    boolean yielded(AnytimeQueue.Turn turn) {
        return turn != null && turn.spent(turnTicks()) || visit != null && visit.shouldYield();
    }

    Parked parked;
    Retained retained;
    int projections;
    final PlanningCostTrace.Stack trace = new PlanningCostTrace.Stack();

    WorkerWork(Thread thread) { this.thread = thread; }

    /** Never keep a completed request on a pool ThreadLocal. */
    static final class Registry {
        private final ConcurrentHashMap<Thread, WorkerWork> registered = new ConcurrentHashMap<>();
        private volatile WorkerWork primary;

        WorkerWork current() {
            var thread = Thread.currentThread();
            var worker = primary;
            if (worker != null && worker.thread == thread) return worker;
            worker = registered.get(thread);
            if (worker == null) worker = registered.computeIfAbsent(thread, WorkerWork::new);
            if (primary == null) primary = worker;
            return worker;
        }

        ManagementMetrics snapshot() { return ManagementMetrics.snapshot(registered.values()); }

        WorkerWork peek() { return registered.get(Thread.currentThread()); }

        // A server-thread snapshot may have warmed the account before a handoff.
        void follow(WorkerWork worker) {
            if (primary != worker) primary = worker;
        }
    }
}
