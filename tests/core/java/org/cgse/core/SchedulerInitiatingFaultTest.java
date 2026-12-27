// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

/** Cancelling queued children during error cleanup must not hide the initiating failure. */
public final class SchedulerInitiatingFaultTest {
    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(5,TimeUnit.SECONDS)) throw new AssertionError("Missing worker synchronization");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError(interrupted);
        }
    }

    private static void run(String mode) throws Exception {
        boolean steal = mode.startsWith("steal");
        boolean inside = mode.startsWith("inside");
        var b = new PlanningBudget(0,100_000,() -> false);
        var primary = new IllegalArgumentException("owner failure");
        var fatal = new AssertionError("hard failure");
        var calls = new AtomicInteger();
        var closes = new AtomicInteger();
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var work = new PlanningScheduler.Work<Integer>() {
            @Override public boolean advance(PlanningScheduler.Slice slice) {
                Supplier<Integer> child = () -> {
                    calls.incrementAndGet();
                    entered.countDown();
                    await(release);
                    if (inside) throw fatal;
                    return 1;
                };
                if (steal) slice.forkStealing(PlanningBudget.Phase.SOLVE,List.of(child,child));
                else slice.fork(List.of(child));
                // With a single worker the child can only start after retire()
                // has cancelled the budget in response to our primary fault.
                if (inside) await(entered);
                release.countDown();
                if (mode.endsWith("Wrapped")) throw new CompletionException(primary);
                if (!inside && mode.endsWith("Fatal")) throw fatal;
                throw primary;
            }
            @Override public Integer result() { throw new AssertionError("owner failed"); }
            @Override public void close() { closes.incrementAndGet(); }
        };
        try (var scheduler = new PlanningScheduler(inside?2:1,1,64,10_000_000L)) {
            Throwable actual = null;
            try { scheduler.submit(work,b).get(7,TimeUnit.SECONDS); }
            catch (CancellationException | ExecutionException failed) {
                actual = failed;
                while ((actual instanceof ExecutionException || actual instanceof CompletionException) && actual.getCause()!=null)
                    actual = actual.getCause();
            }
            System.out.println(mode+" calls="+calls.get()+" closes="+closes.get()+" failure="+actual);
            if (calls.get() != (inside?1:0) || closes.get()!=1 || scheduler.pendingRequests()!=0)
                throw new AssertionError("Fixture did not match the intended order");
            Throwable expected = inside || mode.endsWith("Fatal") ? fatal : primary;
            if (actual != expected) throw new AssertionError("Cleanup replaced the initiating error",actual);
        } finally { release.countDown(); }
    }

    public static void main(String[] args) throws Exception {
        if (args.length==0) args = "forkOwner stealOwner forkWrapped stealWrapped forkFatal stealFatal insideFatal".split(" ");
        for (String mode : args) run(mode);
    }
}
