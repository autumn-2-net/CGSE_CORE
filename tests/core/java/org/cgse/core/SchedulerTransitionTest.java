// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.cgse.core.TaskTransition.*;

public final class SchedulerTransitionTest {
    public static void main(String[] args) throws Exception {
        try {
            new TaskTransition(TaskState.WAITING, null);
            throw new AssertionError("wait without dependency");
        } catch (IllegalArgumentException expected) {}
        try {
            new TaskTransition(TaskState.FINISHED, CompletableFuture.completedFuture(null));
            throw new AssertionError("multiple states");
        } catch (IllegalArgumentException expected) {}
        for (int width : new int[]{1, 4}) {
            resume(width, false);
            resume(width, true);
        }
        double before = delayed(true), after = delayed(false);
        if (before != after) throw new AssertionError("delayed retirement changed service " + before + "/" + after);
        fair(false);
        fair(true);
    }

    // One worker ensures the donated task only starts after the dispatch
    // turn has returned. The public notification does not own the receipt.
    private static double delayed(boolean early) throws Exception {
        var b = new PlanningBudget(0, 50, () -> false);
        b.enableAlgorithmMetrics();
        var outer = new AnytimeQueue(b);
        outer.add("parent", "family");
        var children = new AnytimeQueue(b);
        children.add("winner", "leader");
        children.add("competing", "peer");
        try (var scheduler = new PlanningScheduler(1, 1, 16, Long.MAX_VALUE)) {
            var job = scheduler.submit(new PlanningScheduler.Cursor<Integer>() {
                CompletableFuture<List<Integer>> pending;
                @Override public TaskTransition resume(PlanningScheduler.Slice slice) {
                    if (pending != null) {
                        children.finish();
                        return FINISHED;
                    }
                    try (var parent = outer.select().begin(); var child = children.select().begin()) {
                        pending = slice.fork(PlanningBudget.Phase.SOLVE, List.of(() -> {
                            b.charge(5);
                            return 17;
                        }));
                    }
                    if (early) children.finish();
                    return waiting(pending.thenApply(ignored -> null));
                }
                @Override public Integer result() { return pending.join().get(0); }
                @Override public void close() { children.finish(); outer.finish(); }
            }, b);
            if (job.get(5, TimeUnit.SECONDS) != 17 || b.searchWork() != 5)
                throw new AssertionError("child not charged once");
        }
        return b.algorithmMetrics().algorithms().get("family").serviceTicks();
    }

    private static void resume(int workers, boolean cancel) throws Exception {
        var b = new PlanningBudget(0, 6, () -> false);
        var gate = new CompletableFuture<Void>();
        var parked = new CountDownLatch(1);
        var closed = new CountDownLatch(1);
        var changes = new AtomicInteger();
        var inUse = new AtomicBoolean();
        try (var scheduler = new PlanningScheduler(workers, 2, 4, Long.MAX_VALUE)) {
            var job = scheduler.submit(new PlanningScheduler.Cursor<Integer>() {
                @Override public TaskTransition resume(PlanningScheduler.Slice slice) {
                    if (!inUse.compareAndSet(false, true)) throw new AssertionError("double owner");
                    try {
                        b.charge(1);
                        return switch (changes.incrementAndGet()) {
                            case 1, 2 -> RUNNABLE;
                            case 3 -> YIELDED;
                            case 4 -> {
                                parked.countDown();
                                yield waiting(gate.thenApply(v -> null));
                            }
                            case 5 -> {
                                if (!gate.isDone()) throw new AssertionError("premature resumption");
                                yield RUNNABLE;
                            }
                            case 6 -> FINISHED;
                            default -> throw new AssertionError("late wake");
                        };
                    } finally { inUse.set(false); }
                }
                @Override public CompletableFuture<?> waitingFor() {
                    throw new AssertionError("scheduler sampled a second notification");
                }
                @Override public Integer result() { return changes.get(); }
                @Override public void close() {
                    if (inUse.get() || closed.getCount() == 0) throw new AssertionError("early or repeated close");
                    closed.countDown();
                }
            }, b);
            if (!parked.await(5, TimeUnit.SECONDS)) throw new AssertionError("never parked");
            if (cancel) {
                if (!job.cancel(false) || !closed.await(5, TimeUnit.SECONDS) || gate.isDone())
                    throw new AssertionError("cancellation consumed a foreign signal");
                gate.complete(null);
                if (changes.get() != 4 || b.searchWork() != 4) throw new AssertionError("revived cancelled work");
            } else {
                gate.complete(null);
                if (job.get(5, TimeUnit.SECONDS) != 6 || b.searchWork() != 6 || closed.getCount() != 0)
                    throw new AssertionError("lost or duplicated transition");
            }
        }
    }

    // A short series of atomic transitions can use the rest of its visit.
    // A cursor doing no metered work must also let the next owner run.
    private static void fair(boolean charged) throws Exception {
        var log = new ArrayList<Integer>();
        var first = new CountDownLatch(1);
        var start = new CountDownLatch(1);
        var a = new PlanningBudget(0, 8, () -> false);
        var b = new PlanningBudget(0, 8, () -> false);
        try (var scheduler = new PlanningScheduler(1, 2, 3, Long.MAX_VALUE)) {
            class Counter implements PlanningScheduler.Cursor<Integer> {
                final int id;
                int count;
                Counter(int id) { this.id = id; }
                @Override public TaskTransition resume(PlanningScheduler.Slice slice) {
                    if (id == 1 && count == 0) {
                        first.countDown();
                        try { if (!start.await(5, TimeUnit.SECONDS)) throw new AssertionError("missing peer"); }
                        catch (InterruptedException e) { throw new AssertionError(e); }
                    }
                    if (charged && !slice.nextUncharged()) throw new AssertionError("overdrawn slice");
                    if (charged) slice.budget().charge(1);
                    log.add(id);
                    return ++count == 5 ? FINISHED : RUNNABLE;
                }
                @Override public Integer result() { return count; }
            }
            var one = scheduler.submit(new Counter(1), a);
            if (!first.await(5, TimeUnit.SECONDS)) throw new AssertionError("lost first owner");
            var two = scheduler.submit(new Counter(2), b);
            start.countDown();
            if (one.get(5, TimeUnit.SECONDS) != 5 || two.get(5, TimeUnit.SECONDS) != 5
                    || !log.equals(List.of(1,1,1, 2,2,2, 1,1, 2,2))
                    || a.searchWork() != (charged ? 5 : 0) || b.searchWork() != a.searchWork())
                throw new AssertionError("slice skew " + log);
        }
    }
}
