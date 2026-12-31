// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.function.Supplier;

/**
 * Compete a retained count vector against a search over all production counts.
 * A fixed order is positive-only. Its rejection or secondary archive placement
 * must leave the general search and its closure authority intact.
 */
final class SeedOrderSearch<K> implements AutoCloseable, PlanningBudget.Reclaimable {
    private static final String REORDER = "graph.seeds.reorder";
    private final Supplier<IncumbentOrder<K>> restart;
    private final PlanningBudget budget;
    private final BackwardCoverability<?> general;
    private final AnytimeQueue queue;
    private final AnytimeQueue.Ticket fixed, flexible;
    private IncumbentOrder<K> reschedule;
    private BackwardCoverability.Result result;
    private PlanStep witness;
    private boolean fixedDone, generalDone, fromFixed;

    SeedOrderSearch(BackwardCoverability<?> general, Supplier<IncumbentOrder<K>> restart, PlanningBudget budget) {
        this.general = general;
        this.restart = restart;
        this.budget = budget;
        fixedDone = restart == null || !budget.algorithmEnabled(REORDER);
        if (fixedDone) {
            queue = null;
            fixed = flexible = null;
        } else {
            queue = new AnytimeQueue(budget);
            fixed = queue.add("retained counts", REORDER);
            flexible = queue.add("all counts");
        }
    }

    TaskState step() {
        if (result != null) return TaskState.FINISHED;
        var ticket = queue == null ? null : queue.select();
        try (var turn = ticket == null ? null : ticket.begin()) {
            if (ticket != null && ticket == fixed) {
                if (reschedule == null) reschedule = restart.get();
                if (!reschedule.step()) return TaskState.YIELDED;
                witness = reschedule.word();
                ticket.finish();
                fixedDone = true;
                reschedule.close();
                reschedule = null;
                if (witness != null) {
                    budget.attribute(witness, REORDER);
                    fromFixed = true;
                    result = BackwardCoverability.Result.WITNESS;
                }
            } else {
                if (!general.step()) return TaskState.YIELDED;
                if (general.result() == BackwardCoverability.Result.UNKNOWN) {
                    generalDone = true;
                    if (ticket != null) ticket.finish();
                } else {
                    witness = general.witness();
                    result = general.result();
                }
            }
            if (fixedDone && generalDone) result = BackwardCoverability.Result.UNKNOWN;
            return result == null ? TaskState.YIELDED : TaskState.FINISHED;
        }
    }

    PlanStep witness() { return witness; }
    BackwardCoverability.Result result() { return result; }

    boolean resumeAfterRejection() {
        if (result != BackwardCoverability.Result.WITNESS) return false;
        if (!fromFixed && !general.resumeAfterRejection()) {
            generalDone = true;
            if (flexible != null) flexible.finish();
        }
        result = null;
        witness = null;
        fromFixed = false;
        return !fixedDone || !generalDone;
    }

    @Override public void trim(long request, PlanningBudget.Pressure level) {
        // Only registered while an independent verification owns the word.
        // Retiring a parked cursor drops its ability to close a support.
        if (level == PlanningBudget.Pressure.RETIRE) close();
    }

    @Override public void close() {
        if (queue != null) queue.finish();
        if (reschedule != null) reschedule.close();
        reschedule = null;
        general.close();
        fixedDone = generalDone = true;
        result = BackwardCoverability.Result.UNKNOWN;
    }
}
