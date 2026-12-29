// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongSupplier;

import static java.math.BigInteger.ONE;
import static java.math.BigInteger.TWO;
import static org.cgse.core.CountAnytimeTest.check;
import static org.cgse.core.CountAnytimeTest.make;
import static org.cgse.core.CountAnytimeTest.queue;

/** Interrupt a real split while a worker is transferring its children to the frontier. */
public final class CountTreeDrainTest {
    private static void await(CountDownLatch latch) {
        try {
            check(latch.await(8, TimeUnit.SECONDS), "worker barrier did not drain");
        } catch (InterruptedException interrupted) {
            throw new AssertionError(interrupted);
        }
    }

    private static final class Gate implements LongSupplier {
        final CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        final AtomicBoolean armed = new AtomicBoolean();
        volatile boolean expired;

        public long getAsLong() {
            if (armed.get()) for (var frame : Thread.currentThread().getStackTrace()) {
                if (frame.getClassName().equals(IntegerCountSearch.class.getName()) &&
                        frame.getMethodName().equals("enqueue") && armed.compareAndSet(true, false)) {
                    entered.countDown();
                    await(release);
                    break;
                }
            }
            return expired ? TimeUnit.SECONDS.toNanos(1) : 0;
        }
    }

    // Install only complementary partitions, never a result or a proof flag.
    private static void prepare(IntegerCountSearch<String> search, int depth) throws Exception {
        var split = IntegerCountBranch.class.getDeclaredMethod("splitPoint", ExactRational[].class, int.class);
        split.setAccessible(true);
        var point = new ExactRational[3];
        Arrays.fill(point, new ExactRational(ONE, TWO));
        var pending = queue(search, "pending");
        for (int i = 0; i < depth; i++) {
            int size = pending.size();
            check(size == 1 << i, "incomplete partition");
            for (var branch : pending) split.invoke(branch, point, i);
            if (i + 1 < depth) for (int j = 0; j < size; j++) check(!search.step(), "unexpected completion");
        }
    }

    private static void run(int depth, boolean cancel) throws Exception {
        var gate = new Gate();
        var budget = new PlanningBudget(50, 1_000_000, 64L << 20, () -> false, gate);
        var rules = List.of(make("a", "A", "T"), make("b", "B", "T"), make("c", "C", "T"));
        var stock = Map.of("A", 1L, "B", 1L, "C", 1L);
        try (var search = new IntegerCountSearch<>(new GraphCompiler<>(rules), "T", 1, stock, Map.of(),
                Set.of(), Set.of(), false, true, budget, 0);
             var scheduler = new PlanningScheduler(2, 1, 4096, 2_000_000)) {
            prepare(search, depth);
            var closed = new CountDownLatch(1);
            var clean = new AtomicBoolean();
            var work = new PlanningScheduler.Work<PlanningBudget.Limit>() {
                public boolean advance(PlanningScheduler.Slice slice) { return search.step(slice); }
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
            gate.armed.set(true);
            var future = scheduler.submit(work, budget);
            try {
                await(gate.entered);
                if (cancel) check(future.cancel(false), "cancellation lost");
                else gate.expired = true;
                check(closed.getCount() == 1 && budget.reservedBytes() > 0, "released a live worker");
            } finally {
                gate.release.countDown();
            }
            await(closed);
            check(clean.get(), "owner cleanup failed or returned before tree release");
            if (cancel) check(future.isCancelled(), "cancellation downgraded");
            else check(future.get(8, TimeUnit.SECONDS) == PlanningBudget.Limit.TIMEOUT, "wrong limit");
            check(!search.infeasible() && search.result() == null, "interrupted split became a conclusion");
        }
    }

    // The parents already split before submission. Their visits do no new
    // arithmetic, but handing a child to a worker costs the last service unit.
    private static void exhaustedVisit(int depth) throws Exception {
        var budget = new PlanningBudget(0, 1_000_000, 64L << 20, () -> false, System::nanoTime);
        var rules = List.of(make("a", "A", "T"), make("b", "B", "T"), make("c", "C", "T"));
        try (var search = new IntegerCountSearch<>(new GraphCompiler<>(rules), "T", 1,
                Map.of("A", 1L, "B", 1L, "C", 1L), Map.of(), Set.of(), Set.of(), false, true, budget, 0);
             var scheduler = new PlanningScheduler(2, 1, 1, TimeUnit.SECONDS.toNanos(1))) {
            prepare(search, depth);
            var pending = queue(search, "pending");
            var turn = new PlanningScheduler.Work<Integer>() {
                boolean started;

                public boolean advance(PlanningScheduler.Slice slice) {
                    if (started) return true;
                    started = true;
                    check(!search.step(slice) && search.waitingFor() != null, "split wave was not dispatched");
                    return false;
                }

                public CompletableFuture<?> waitingFor() { return search.waitingFor(); }
                public Integer result() { return pending.size(); }
                public void close() { search.close(); }
            };
            check(scheduler.submit(turn, budget).get(8, TimeUnit.SECONDS) == 1 << depth,
                    "worker started a child without service after dispatch");
            check(budget.reservedBytes() == 0, "pending children leaked after a bounded visit");
        }
    }

    public static void main(String[] args) throws Exception {
        // Two or four initial partitions exercise both forkStealing paths.
        for (int depth : new int[]{2, 3}) {
            run(depth, true);
            run(depth, false);
            exhaustedVisit(depth);
        }
    }
}
