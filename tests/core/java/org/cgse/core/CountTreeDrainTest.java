// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

import static org.cgse.core.CountAnytimeTest.*;

/** Cancel a real split without releasing graph and integer state under a worker. */
public final class CountTreeDrainTest {
    private static void await(CountDownLatch latch) {
        try {
            check(latch.await(8, TimeUnit.SECONDS), "worker barrier did not drain");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError(interrupted);
        }
    }

    private static final class Gate {
        final CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        volatile Thread coordinator;
        volatile boolean active, expired;

        boolean observe() {
            if (active && coordinator != Thread.currentThread()) {
                entered.countDown();
                await(release);
            }
            return false;
        }
    }

    private static void run(boolean cancel) throws Exception {
        var gate = new Gate();
        var budget = new PlanningBudget(50, 1_000_000, 64L << 20,
                gate::observe, () -> gate.expired ? TimeUnit.SECONDS.toNanos(1) : 0);
        try (var search = press(budget, false, 0);
             var scheduler = new PlanningScheduler(2, 1, 4096, 2_000_000)) {
            var closed = new CountDownLatch(1);
            var clean = new AtomicBoolean();
            var work = new PlanningScheduler.Work<PlanningBudget.Limit>() {
                public boolean advance(PlanningScheduler.Slice slice) {
                    gate.coordinator = Thread.currentThread();
                    gate.active = true;
                    try { return search.step(slice); }
                    finally {
                        // The same pool thread may run a donated partition as
                        // soon as this callback returns. Gate that worker too.
                        gate.active = search.waitingFor() != null;
                        gate.coordinator = null;
                    }
                }
                public CompletableFuture<?> waitingFor() { return search.waitingFor(); }
                public PlanningBudget.Limit result() { throw new AssertionError("lost interruption"); }
                public PlanningBudget.Limit limited(PlanningBudget.Exhausted stop) { return stop.limit(); }
                public void close() {
                    try {
                        search.close();
                        clean.set(budget.reservedBytes() == 0);
                    } finally {
                        closed.countDown();
                    }
                }
            };
            var future = scheduler.submit(work, budget);
            try {
                await(gate.entered);
                if (cancel) check(future.cancel(false), "cancellation lost");
                else gate.expired = true;
                check(closed.getCount() == 1 && budget.reservedBytes() > 0, "released a live worker");
            } finally {
                gate.active = false;
                gate.release.countDown();
            }
            await(closed);
            check(clean.get(), "owner cleanup failed or returned before tree release");
            if (cancel) check(future.isCancelled(), "cancellation downgraded");
            else check(future.get(8, TimeUnit.SECONDS) == PlanningBudget.Limit.TIMEOUT, "wrong limit");
            check(!search.infeasible() && search.result() == null, "interrupted split became a conclusion");
        }
    }

    private static void handoffs(int branches, int quantum) throws Exception {
        var budget = new PlanningBudget(0, 1_000_000, 64L << 20, () -> false, System::nanoTime);
        try (var scheduler = new PlanningScheduler(2, 1, quantum, TimeUnit.SECONDS.toNanos(1))) {
            var turn = new PlanningScheduler.Work<List<Long>>() {
                CompletableFuture<List<Long>> wave;

                public boolean advance(PlanningScheduler.Slice slice) {
                    if (wave != null) return true;
                    Supplier<Long> task = () -> {
                        long before = budget.serviceTicks();
                        boolean ready = slice.tryDispatchWorker();
                        if (ready) check(!budget.yieldRequested(), "handoff left no service for child");
                        long charge = budget.serviceSince(before);
                        check(charge == (ready ? 1L : 0L), "wrong handoff charge");
                        check(!slice.tryDispatchWorker(), "worker spent the child's last service unit");
                        return budget.serviceSince(before);
                    };
                    wave = slice.forkStealing(PlanningBudget.Phase.SOLVE, Collections.nCopies(branches, task));
                    return false;
                }

                public CompletableFuture<?> waitingFor() { return wave; }
                public List<Long> result() { return wave.join(); }
            };
            var costs = scheduler.submit(turn, budget).get(8, TimeUnit.SECONDS);
            check(costs.size() == branches && costs.contains(quantum - 1L), "unexercised dispatch");
            check(costs.stream().mapToLong(Long::longValue).sum() <= 2L * (quantum - 1),
                    "supplier boundary restarted a worker visit");
            for (long charge : costs) check(charge < quantum, "worker exceeded its visit");
            check(budget.reservedBytes() == 0, "pending children leaked after a bounded visit");
        }
    }

    public static void main(String[] args) throws Exception {
        run(true);
        run(false);
        // Two or four initial partitions exercise both forkStealing paths.
        for (int branches : new int[]{2, 4}) for (int quantum : new int[]{1, 2}) handoffs(branches, quantum);
    }
}
