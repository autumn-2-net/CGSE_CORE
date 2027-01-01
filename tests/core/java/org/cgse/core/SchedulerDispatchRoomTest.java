// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/** Width is a dispatch hint. Actual operations still debit the shared ledgers. */
public final class SchedulerDispatchRoomTest {
    private static final int SLICE = 8;

    public static void main(String[] args) throws Exception {
        try (var scheduler = new PlanningScheduler(4, 1, SLICE, Long.MAX_VALUE)) {
            limits(scheduler);
            inherited(scheduler, 0, 0, false);
            inherited(scheduler, 5, 0, false);
            inherited(scheduler, 5, 0, true);
            inherited(scheduler, 6, 0, true);
            inherited(scheduler, 1, 6, false);
            inherited(scheduler, 3, 7, false);
            empty(scheduler);
            waveReceipt(scheduler);
            exhaustedVisit(scheduler);
            finalCharge(scheduler);
        }
    }

    private static void limits(PlanningScheduler scheduler) throws Exception {
        var budget = new PlanningBudget(0, 4, 5, 0, 1L << 20, () -> false, System::nanoTime);
        scheduler.submit(new PlanningScheduler.Work<Void>() {
            public boolean advance(PlanningScheduler.Slice slice) {
                if (slice.searchWidth(2) != 2 || slice.compilationWidth(1) != 1)
                    throw new AssertionError("Dispatched more than ready");
                budget.charge(2);
                budget.compilationCharge(2);
                if (slice.searchWidth() != 2 || slice.compilationWidth(4) != 3)
                    throw new AssertionError("Mixed compilation and search grants");
                budget.dispatch(4);
                if (slice.searchWidth() != 1 || slice.compilationWidth(4) != 1)
                    throw new AssertionError("Exhausted FIFO visit donated more work");
                return true;
            }

            public Void result() { return null; }
        }, budget).get(10, TimeUnit.SECONDS);
        if (budget.searchWork() != 2 || budget.compilationWork() != 2)
            throw new AssertionError("Sizing a wave charged real work");
    }

    private static void inherited(PlanningScheduler scheduler, int paid, int admissions,
                                  boolean fractional) throws Exception {
        var budget = new PlanningBudget(0, 100, () -> false);
        var stage = new PlanningBudget(0, 100, () -> false);
        int expected = SLICE - Math.max(admissions, paid + (fractional ? 1 : 0));
        var job = new PlanningScheduler.Work<List<Integer>>() {
            boolean paused;
            CompletableFuture<List<Integer>> wave;

            public boolean advance(PlanningScheduler.Slice slice) {
                if (!paused) {
                    for (int i = 0; i < admissions; i++)
                        if (!slice.nextUncharged()) throw new AssertionError("Dropped admission");
                    budget.charge(paid / 2);
                    var child = slice.withBudget(stage);
                    child.budget().dispatch(paid - paid / 2);
                    if (fractional) {
                        budget.operation(PlanningBudget.Operation.SCAN, 0);
                        stage.operation(PlanningBudget.Operation.SCAN, 0);
                    }
                    paused = true;
                    return false;
                }
                if (wave != null) return true;
                if (slice.searchWidth(2) != 2) throw new AssertionError("Lost independent worker");
                wave = slice.fork(PlanningBudget.Phase.SOLVE, Collections.nCopies(2, () -> useRemainder(budget)));
                return false;
            }

            public CompletableFuture<?> waitingFor() { return wave; }
            public List<Integer> result() { return wave.join(); }
        };
        var receipts = scheduler.submit(job, budget).get(10, TimeUnit.SECONDS);
        if (!receipts.equals(List.of(expected, expected)) ||
                budget.searchWork() != paid / 2 + 2L * expected + (fractional ? 1 : 0) ||
                stage.searchWork() != (fractional ? 1 : 0))
            throw new AssertionError("Expected " + expected + " per lane, got " + receipts);
    }

    private static int useRemainder(PlanningBudget budget) {
        int steps = 0;
        do {
            budget.charge(1);
            steps++;
        } while (budget.continueTurn());
        return steps;
    }

    private static void empty(PlanningScheduler scheduler) throws Exception {
        var budget = new PlanningBudget(0, 100, () -> false);
        var job = new PlanningScheduler.Work<Integer>() {
            CompletableFuture<List<Integer>> wave;
            int batch;

            public boolean advance(PlanningScheduler.Slice slice) {
                if (batch == 0) {
                    for (int i = 0; i < 3; i++)
                        if (!slice.nextUncharged()) throw new AssertionError("Dropped admission");
                    wave = slice.fork(PlanningBudget.Phase.SOLVE, List.of(() -> 0));
                } else if (batch == 1) {
                    budget.charge(3);
                    wave = slice.fork(PlanningBudget.Phase.SOLVE, List.of(() -> useRemainder(budget)));
                } else return true;
                batch++;
                return false;
            }

            public CompletableFuture<?> waitingFor() { return wave; }
            public Integer result() { return wave.join().get(0); }
        };
        if (scheduler.submit(job, budget).get(10, TimeUnit.SECONDS) != SLICE - 3 || budget.searchWork() != SLICE)
            throw new AssertionError("Empty wave turned admissions into paid service");
    }

    private static void waveReceipt(PlanningScheduler scheduler) throws Exception {
        var budget = new PlanningBudget(0, 100, () -> false);
        var job = new PlanningScheduler.Work<List<Integer>>() {
            CompletableFuture<List<Integer>> wave;
            int batch;

            public boolean advance(PlanningScheduler.Slice slice) {
                if (batch == 0) {
                    budget.charge(2);
                    wave = slice.fork(PlanningBudget.Phase.SOLVE, List.of(
                            () -> { budget.charge(1); return 1; },
                            () -> { budget.charge(3); return 3; }));
                } else if (batch == 1) {
                    // Overlapping work consumes max(1, 3) of the six service
                    // units left. Both suppliers pay the global account.
                    wave = slice.fork(PlanningBudget.Phase.SOLVE,
                            Collections.nCopies(2, () -> useRemainder(budget)));
                } else if (batch == 2) {
                    if (!wave.join().equals(List.of(3, 3))) throw new AssertionError("Bad receipt " + wave.join());
                    // The prior workers used the rest. The resumed coordinator
                    // starts a new visit and may donate the full duration.
                    wave = slice.fork(PlanningBudget.Phase.SOLVE, List.of(() -> useRemainder(budget)));
                } else return true;
                batch++;
                return false;
            }

            public CompletableFuture<?> waitingFor() { return wave; }
            public List<Integer> result() { return wave.join(); }
        };
        if (!scheduler.submit(job, budget).get(10, TimeUnit.SECONDS).equals(List.of(SLICE)) ||
                budget.searchWork() != 2 + 1 + 3 + 2 * 3 + SLICE)
            throw new AssertionError("Incorrect wave settlement");
    }

    private static void exhaustedVisit(PlanningScheduler scheduler) throws Exception {
        var budget = new PlanningBudget(0, 100, () -> false);
        var queue = new AnytimeQueue(budget);
        queue.add("task", 2L * PlanningBudget.WORK_SCALE, 0);
        queue.add("peer");
        var job = new PlanningScheduler.Work<Integer>() {
            CompletableFuture<List<Integer>> wave;

            public boolean advance(PlanningScheduler.Slice slice) {
                if (wave != null) return true;
                budget.charge(SLICE);
                long before = scheduler.slices();
                try (var turn = queue.select().begin()) {
                    if (slice.searchWidth() > 1) throw new AssertionError("Automatic donation from an empty visit");
                    // Public fork must still execute this mandatory partition,
                    // after dequeue and under the outstanding two-unit ticket.
                    wave = slice.fork(PlanningBudget.Phase.SOLVE, List.of(() -> {
                        if (scheduler.slices() <= before) throw new AssertionError("Ran inline");
                        return useRemainder(budget);
                    }));
                }
                return false;
            }

            public CompletableFuture<?> waitingFor() { return wave; }
            public Integer result() { return wave.join().get(0); }
        };
        if (scheduler.submit(job, budget).get(10, TimeUnit.SECONDS) != 2 || budget.searchWork() != SLICE + 2)
            throw new AssertionError("Dequeue reset the competitor grant");
    }

    private static void finalCharge(PlanningScheduler scheduler) throws Exception {
        var budget = new PlanningBudget(0, 1, () -> false);
        var job = new PlanningScheduler.Work<Boolean>() {
            CompletableFuture<List<Boolean>> wave;

            public boolean advance(PlanningScheduler.Slice slice) {
                if (wave != null) return true;
                wave = slice.fork(PlanningBudget.Phase.SOLVE, List.of(() -> {
                    budget.charge(1);
                    return slice.tryDispatchWorker();
                }));
                return false;
            }

            public CompletableFuture<?> waitingFor() { return wave; }
            public Boolean result() { return wave.join().get(0); }
        };
        if (scheduler.submit(job, budget).get(10, TimeUnit.SECONDS) || budget.searchWork() != 1)
            throw new AssertionError("Unfunded steal");
    }
}
