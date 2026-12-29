// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** A completed snapshot future does not join the external calls using its planning account. */
public final class SnapshotAccountRetirementTest {
    private static void check(boolean ok, String reason) {
        if (!ok) throw new AssertionError(reason);
    }

    private static void rejectEntry(PlanningBudget budget) {
        try (var ignored = budget.work(PlanningBudget.Phase.SNAPSHOT)) {
            throw new AssertionError("retired account admitted a new participant");
        } catch (CancellationException expected) { }
    }

    private static void run(boolean review, boolean cancel) throws Exception {
        var pool = new PlanningMemory(128);
        var parent = new PlanningBudget(0, 100_000, 100_000, 8192, 64L << 20,
                () -> false, System::nanoTime).memory(pool);
        var child = review ? parent.reviewAttempt(() -> false) : parent.independentSolve(() -> false);
        var parked = new CompletableFuture<Void>();
        var closes = new AtomicInteger();
        try (var scheduler = new PlanningScheduler(1, 2, 8, 100_000_000L)) {
            var request = scheduler.submit(new PlanningScheduler.Work<Integer>() {
                public boolean advance(PlanningScheduler.Slice slice) { return parked.isDone(); }
                public CompletableFuture<?> waitingFor() { return parked; }
                public Integer result() { return 1; }
                public void close() { closes.incrementAndGet(); parked.cancel(false); }
            }, parent);
            // A one-worker FIFO fence leaves the request parked with no scheduler slice active.
            scheduler.submit(new PlanningScheduler.Work<Integer>() {
                public boolean advance(PlanningScheduler.Slice slice) { return true; }
                public Integer result() { return 2; }
            }, new PlanningBudget(0, 100, () -> false)).get(5, TimeUnit.SECONDS);

            var entered = new CountDownLatch(1);
            var leave = new CountDownLatch(1);
            var provider = new FutureTask<Void>(() -> {
                try (var ignored = child.work(PlanningBudget.Phase.SNAPSHOT)) {
                    child.reserve(64);
                    entered.countDown();
                    check(leave.await(5, TimeUnit.SECONDS), "provider blocked");
                }
                return null;
            });
            var server = new Thread(provider, "test-snapshot-provider");
            server.setDaemon(true);
            server.start();
            try {
                check(entered.await(5, TimeUnit.SECONDS), "provider did not enter");
                try (var ignored = parent.work(PlanningBudget.Phase.SNAPSHOT)) {
                    parent.reserve(32);
                    if (cancel) {
                        check(request.cancel(false) && parked.isCancelled(), "request did not cancel");
                    } else {
                        parked.complete(null);
                        check(request.get(5, TimeUnit.SECONDS) == 1, "result lost");
                    }
                    check(closes.get() == 1 && pool.used() == 96, "released while both providers were active");
                    rejectEntry(child);
                    parent.release(8);
                }
                parent.closeMemory();
                rejectEntry(parent);
                check(pool.used() == 88, "first exit released the other provider");
            } finally {
                leave.countDown();
                provider.get(5, TimeUnit.SECONDS);
            }
            check(pool.used() == 0, "last exit did not release the remainder");
            parent.release(24);
            child.release(64);
            check(pool.used() == 0 && parent.reservedBytes() == 0 && child.reservedBytes() == 0,
                    "late cleanup double-released the account");
        }
    }

    public static void main(String[] args) throws Exception {
        for (var review : new boolean[]{false, true}) {
            run(review, false);
            run(review, true);
        }
    }
}
