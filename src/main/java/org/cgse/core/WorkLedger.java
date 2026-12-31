// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.concurrent.atomic.AtomicLong;

/**
 * One monotone, global allowance. Both compilation and search use this
 * contract. Admission, attempted cost and rounded work are distinct.
 */
final class WorkLedger {
    final long units;
    private final long limit;
    private final AtomicLong attempted = new AtomicLong();
    private long accepted;

    WorkLedger(long units) {
        this.units = units;
        // Reserve the largest value for saturation, even on an unbounded order.
        limit = units > Long.MAX_VALUE / PlanningBudget.WORK_SCALE
                ? Long.MAX_VALUE - 1 : units * PlanningBudget.WORK_SCALE;
    }

    long ticks() { return attempted.get(); }
    long work() { return PlanningBudget.units(ticks()); }
    long remaining() {
        // Only advertise complete units that the tick counter can represent.
        return Math.max(0, limit - ticks()) / PlanningBudget.WORK_SCALE;
    }
    boolean rejected() { return ticks() > limit; }

    long admitted() {
        long n = ticks();
        return n - refusedAt(n);
    }

    /** A sampled prefix below the limit stays valid across a concurrent refusal.
     * Above it the publishing CAS already froze the accepted prefix. */
    long refusedAt(long sample) {
        return sample <= limit ? 0 : sample - accepted;
    }

    /** The successful path is lock-free and does not allocate. */
    Refusal debit(long ticks) {
        long before;
        do {
            before = attempted.get();
            if (ticks > limit - before) return refuse(ticks);
        } while (!attempted.compareAndSet(before, before + ticks));
        return null;
    }

    record Refusal(long increment, long total) {}

    private synchronized Refusal refuse(long ticks) {
        // A smaller racing debit may still fit. Publish the accepted prefix
        // before the crossing CAS. Later refusals do not move the prefix.
        long before, after;
        do {
            before = attempted.get();
            after = before + Math.min(ticks, Long.MAX_VALUE - before);
            if (before <= limit) accepted = before;
        } while (!attempted.compareAndSet(before, after));
        return new Refusal(after - before, after);
    }
}
