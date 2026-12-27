// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** A request can still be cancelled between the last step and publication. */
public final class SchedulerTerminalCancelTest {
    private static void await(CountDownLatch gate) {
        try {
            if (!gate.await(5, TimeUnit.SECONDS)) throw new AssertionError("transition did not run");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }

    private static void test(String mode) throws Exception {
        var memory = new PlanningMemory(64);
        var budget = new PlanningBudget(0, 100, () -> false).memory(memory);
        var entered = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        var closes = new AtomicInteger();
        var recoveries = new AtomicInteger();
        var error = new AssertionError("terminal error");
        var failed = new IllegalArgumentException("original failure");
        var work = new PlanningScheduler.Work<Integer>() {
            private void pause() {
                entered.countDown();
                await(resume);
            }
            public boolean advance(PlanningScheduler.Slice slice) {
                budget.reserve(32);
                if (mode.equals("limited")) throw new PlanningBudget.Exhausted();
                return true;
            }
            public Integer result() {
                if (!mode.startsWith("close")) pause();
                if (mode.equals("beforeLimited")) throw new CompletionException(new PlanningBudget.Exhausted());
                if (mode.equals("failure")) throw failed;
                return 1;
            }
            public Integer limited(PlanningBudget.Exhausted limit) {
                recoveries.incrementAndGet();
                if (mode.equals("limited")) pause();
                return 2;
            }
            public void close() {
                closes.incrementAndGet();
                if (mode.startsWith("close")) pause();
                budget.release(32);
                if (mode.equals("closeError")) throw error;
                if (mode.equals("closeLimit")) throw new PlanningBudget.Exhausted();
            }
        };
        try (var scheduler = new PlanningScheduler(1, 1, 1, 10000000)) {
            var future = scheduler.submit(work, budget);
            try {
                await(entered);
                if (!mode.equals("control")) budget.cancel();
                if (memory.used() != 32 || future.isDone()) throw new AssertionError("released in callback");
            } finally {
                resume.countDown();
            }
            Throwable outcome = null;
            try {
                int value = future.get(5, TimeUnit.SECONDS);
                if (!mode.equals("control") || value != 1) throw new AssertionError(mode + " published " + value);
            } catch (CancellationException | ExecutionException ex) {
                outcome = PlanRetention.cause(ex);
            }
            if (!(switch (mode) {
                case "control" -> outcome == null;
                case "closeError" -> outcome == error;
                case "failure" -> outcome == failed;
                default -> outcome instanceof CancellationException;
            })) throw new AssertionError(mode, outcome);
            if (closes.get() != 1 || memory.used() != 0 || scheduler.pendingRequests() != 0 ||
                    recoveries.get() != (mode.equals("limited") ? 1 : 0))
                throw new AssertionError(mode + " cleanup or spurious continuation");
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 0) args = "result beforeLimited limited close closeLimit closeError failure control".split(" ");
        for (var mode : args) test(mode);
    }
}
