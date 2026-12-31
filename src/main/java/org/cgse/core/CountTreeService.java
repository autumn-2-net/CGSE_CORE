// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

/**
 * One tree scope, two ways to resume work. The queue sees real worker
 * receipts and runnable intervals. It grants no extra time or search ticks.
 * Local accounting rounds worker and coordinator charges together.
 */
final class CountTreeService implements AutoCloseable {
    private final PlanningBudget budget;
    private final PlanningBudget.Charges charges = new PlanningBudget.Charges();
    private final AnytimeQueue queue;
    private final AnytimeQueue.Ticket continuation, frontier;
    private long total;

    CountTreeService(PlanningBudget budget) {
        this.budget = budget;
        queue = AnytimeQueue.variants(budget);
        continuation = queue.add("continuation");
        frontier = queue.add("frontier");
    }

    boolean preferContinuation(boolean hasFrontier, boolean hasContinuation) {
        frontier.ready(hasFrontier);
        continuation.ready(hasContinuation);
        if (!hasFrontier || !hasContinuation) return hasContinuation;
        // Choose a head for this wave. The actual service arrives later,
        // possibly from a stolen partition, through collect().
        var ticket = queue.select();
        ticket.release();
        return ticket == continuation;
    }

    void collect(IntegerCountBranch<?> branch) {
        long paid = branch.drainServiceTicks();
        if (paid != 0) (branch.deferredVisit ? continuation : frontier).account(paid);
        total += charges.addTicks(branch.drainWorkTicks());
    }

    void account(long mark) {
        total += charges.add(budget, mark);
    }

    long work() { return total; }

    @Override public void close() { queue.finish(); }
}
