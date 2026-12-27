// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

/** Completion of an abandoned branch and its buffer release are separate events. */
public final class DeferredReleaseTest {
    enum Stop { NORMAL, CANCEL, ORDINARY, FATAL }

    private static void check(boolean value, String detail) {
        if (!value) throw new AssertionError(detail);
    }

    private static void run(Stop stop) throws Exception {
        var memory = new PlanningMemory(1024);
        var budget = new PlanningBudget(0, 100, 1024, () -> false, () -> 0L).memory(memory);
        var ready = new CountDownLatch(1);
        var released = new AtomicBoolean();
        var closed = new AtomicBoolean();
        var worker = new CompletableFuture<Void>();
        var issue = new IllegalStateException("deferred");
        var fatal = new AssertionError("fatal");
        var order = new PlanningScheduler.Work<Boolean>() {
            public boolean advance(PlanningScheduler.Slice slice) {
                budget.reserve(128);
                Runnable cleanup = () -> {
                    check(released.compareAndSet(false, true), "released twice");
                    budget.release(128);
                    if (stop == Stop.ORDINARY) throw issue;
                    if (stop == Stop.FATAL) throw fatal;
                };
                slice.releaseAfter(worker, cleanup);
                ready.countDown();
                return true;
            }

            public Boolean result() { return released.get(); }
            public void close() { closed.set(true); }
        };

        try (var pool = new PlanningScheduler(1, 2, 1, 10_000_000L)) {
            var answer = pool.submit(order, budget);
            try {
                check(ready.await(5, TimeUnit.SECONDS), "callback not registered");
                // A second job on the same single worker proves that the first
                // job has left its turn without blocking a worker on cleanup.
                var mark = new PlanningScheduler.Work<Boolean>() {
                    public boolean advance(PlanningScheduler.Slice ignored) { return true; }
                    public Boolean result() { return true; }
                };
                check(pool.submit(mark, new PlanningBudget(0, 100, () -> false)).get(5, TimeUnit.SECONDS), "worker stuck");
                check(!answer.isDone() && !closed.get() && memory.used() == 128, "published or closed before release");
                if (stop == Stop.CANCEL) check(answer.cancel(false) && memory.used() == 128, "cancel freed a live buffer");
            } finally {
                worker.complete(null);
            }
            if (stop == Stop.CANCEL) check(answer.isCancelled(), "cancel lost");
            else {
                try {
                    check(answer.get(5, TimeUnit.SECONDS) && stop == Stop.NORMAL, "lost cleanup signal");
                } catch (ExecutionException e) {
                    check(e.getCause() == (stop == Stop.ORDINARY ? issue : fatal) && stop != Stop.NORMAL, "wrong failure");
                }
            }
            check(released.get() && closed.get() && memory.used() == 0 && budget.reservedBytes() == 0,
                    "incomplete drain");
        }
    }

    public static void main(String[] args) throws Exception {
        for (Stop stop : Stop.values()) run(stop);
    }
}
