// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** The existing successful callback test also needs coverage for cancellation while the old owner runs. */
public final class SchedulerCancelledCallbackTest {
    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    private static void run(boolean cancel) throws Exception {
        var pool = new PlanningMemory(128);
        var account = new PlanningBudget(0, 1_000, () -> false).memory(pool);
        var started = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        var closes = new AtomicInteger();
        try (var scheduler = new PlanningScheduler(1, 1, 1, 1_000_000L)) {
            var first = scheduler.submit(new PlanningScheduler.Work<Integer>() {
                public boolean advance(PlanningScheduler.Slice slice) {
                    account.reserve(32);
                    started.countDown();
                    try {
                        check(resume.await(5, TimeUnit.SECONDS), "blocked owner");
                    } catch (InterruptedException e) {
                        throw new AssertionError(e);
                    }
                    return true;
                }
                public Integer result() { return 1; }
                public void close() { account.release(32); closes.incrementAndGet(); }
            }, account);
            CompletableFuture<CompletableFuture<Integer>> handoff;
            try {
                check(started.await(5, TimeUnit.SECONDS), "owner not admitted");
                handoff = first.handle((v, error) -> {
                    check(first.isCancelled() == cancel, "wrong terminal signal");
                    if (cancel) check(closes.get() == 0 && pool.used() == 32, "active work prematurely retired");
                    System.out.println("cancel=" + cancel + " pending=" + scheduler.pendingRequests());
                    // New request, new work and a different memory account. The callback does not wait.
                    return scheduler.submit(new PlanningScheduler.Work<Integer>() {
                        public boolean advance(PlanningScheduler.Slice slice) { return true; }
                        public Integer result() { return 2; }
                    }, new PlanningBudget(0, 1_000, () -> false).memory(pool));
                });
                if (cancel) check(first.cancel(false), "lost cancellation");
            } finally {
                resume.countDown();
            }
            check(handoff.get(5, TimeUnit.SECONDS).get(5, TimeUnit.SECONDS) == 2, "successor rejected");
            check(closes.get() == 1 && pool.used() == 0 && scheduler.pendingRequests() == 0, "bad final ownership");
        }
    }

    public static void main(String[] args) throws Exception {
        for (var arg : args.length == 0 ? new String[]{"control", "cancel"} : args) run(arg.equals("cancel"));
    }
}
