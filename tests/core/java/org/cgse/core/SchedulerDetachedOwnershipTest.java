// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

/** An admission slot and the lifetime of the resources in that slot differ. */
public final class SchedulerDetachedOwnershipTest {
    static final class Runner implements PlanningScheduler.Work<Integer> {
        final CountDownLatch child = new CountDownLatch(1);
        final CountDownLatch resume = new CountDownLatch(1);
        final CountDownLatch closed = new CountDownLatch(1);
        final AtomicInteger advances = new AtomicInteger(), closes = new AtomicInteger();
        CompletableFuture<?> waiting;
        @Override public boolean advance(PlanningScheduler.Slice slice) {
            if (advances.incrementAndGet() != 1) return true;
            waiting = slice.fork(List.of(() -> {
                slice.budget().reserve(64);
                try {
                    child.countDown();
                    if (!resume.await(5, TimeUnit.SECONDS)) throw new AssertionError("retire");
                } catch (InterruptedException e) {
                    throw new AssertionError(e);
                } finally {
                    slice.budget().release(64);
                }
                return 1;
            }));
            return false;
        }
        @Override public Integer result() { return 7; }
        @Override public CompletableFuture<?> waitingFor() { return waiting; }
        @Override public void close() { closes.incrementAndGet(); closed.countDown(); }
    }

    static void check(String mode) throws Exception {
        var pool = new PlanningMemory(256);
        var owner = new Runner();
        var account = new PlanningBudget(0, 2048, () -> false).memory(pool);
        boolean cancel = mode.equals("cancel") || mode.equals("retiring");
        boolean shared = mode.equals("cancel") || mode.equals("foreign");
        try (var main = new PlanningScheduler(2, 2, 8, 100_000_000);
             var other = new PlanningScheduler(1, 1, 8, 100_000_000)) {
            var f = main.submit(owner, account);
            try {
                if (!owner.child.await(5,TimeUnit.SECONDS)) throw new AssertionError("child start");
                if (cancel) {
                    if (!f.cancel(false) || main.pendingRequests() != 0) throw new AssertionError("cancel");
                }
                var scheduler = shared ? other : main;
                var fresh = new PlanningBudget(0, 2048, () -> false).memory(pool);
                try {
                    var second = scheduler.submit(owner, fresh);
                    second.get(2,TimeUnit.SECONDS);
                    throw new AssertionError("second ran");
                } catch (ExecutionException e) {
                    if (!(e.getCause() instanceof IllegalStateException)) throw e;
                } catch (IllegalStateException expected) {
                } finally { fresh.closeMemory(); }
                try {
                    var second = scheduler.submit(new PlanningScheduler.Work<Integer>() {
                        public boolean advance(PlanningScheduler.Slice slice) { return true; }
                        public Integer result() { return 19; }
                    }, account);
                    second.get(2,TimeUnit.SECONDS);
                    throw new AssertionError("stolen account");
                } catch (ExecutionException e) {
                    if (!(e.getCause() instanceof IllegalStateException)) throw e;
                } catch (IllegalStateException expected) {}
                if (pool.used() != 64 || owner.advances.get()!=1 || owner.closes.get()!=0)
                    throw new AssertionError(mode + " used=" + pool.used() + " closes=" + owner.closes);
            } finally { owner.resume.countDown(); }
            if (!cancel && f.get(5, TimeUnit.SECONDS) != 7) throw new AssertionError("result");
            if (!owner.closed.await(5,TimeUnit.SECONDS) || owner.closes.get()!=1 || pool.used()!=0)
                throw new AssertionError("drain");
        }
    }

    public static void main(String[] args) throws Exception {
        for (String s : args.length == 0 ? new String[]{"cancel","retiring","foreign","open"} : args) check(s);
    }
}
