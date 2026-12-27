// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.Supplier;

/** Three distinct causes in one wave, regardless of worker claim order. */
public final class SchedulerTripleFaultTest {
    static Throwable root(Throwable x) {
        while ((x instanceof CompletionException || x instanceof ExecutionException) && x.getCause()!=null)
            x=x.getCause();
        return x;
    }

    private static void run(String mode) throws Exception {
        boolean steal = mode.startsWith("steal");
        var b = new PlanningBudget(0,100_000,() -> false);
        var limit = new PlanningBudget.Exhausted(PlanningBudget.Limit.SEARCH_LIMIT);
        var cancel = new CancellationException("cohort cancelled");
        var fatal = new AssertionError("cohort assertion");
        var failed = new AtomicReference<Throwable>();
        var calls = new AtomicInteger();
        var closes = new AtomicInteger();
        Supplier<Integer> a = () -> { calls.incrementAndGet(); throw limit; };
        Supplier<Integer> c = () -> { calls.incrementAndGet(); throw cancel; };
        Supplier<Integer> z = () -> { calls.incrementAndGet(); throw new CompletionException(fatal); };
        // On two stealing workers the third task can only be claimed AFTER
        // a runner has already processed one of the two softer failures.
        var parts = mode.endsWith("Reversed") ? List.of(c,a,z) : List.of(a,c,z);
        var work = new PlanningScheduler.Work<Integer>() {
            CompletableFuture<List<Integer>> done;
            public boolean advance(PlanningScheduler.Slice slice) {
                if (done==null) {
                    done=steal ? slice.forkStealing(PlanningBudget.Phase.SOLVE,parts) : slice.fork(parts);
                    return false;
                }
                try { done.join(); }
                catch (RuntimeException ex) { failed.set(root(ex)); throw ex; }
                return true;
            }
            public CompletableFuture<?> waitingFor() { return done; }
            public Integer result() { return 1; }
            public Integer limited(PlanningBudget.Exhausted e) { return 2; }
            public void close() { closes.incrementAndGet(); }
        };
        try (var scheduler = new PlanningScheduler(steal?2:3,1,64,10_000_000L)) {
            Throwable actual = null;
            try { scheduler.submit(work,b).get(5,TimeUnit.SECONDS); }
            catch (CancellationException | ExecutionException e) { actual=root(e); }
            System.out.println(mode+" projected="+failed.get()+" owner="+actual+" calls="+calls.get()+" closes="+closes.get());
            if (actual!=fatal || failed.get()!=fatal || closes.get()!=1 || calls.get()!=3 || scheduler.pendingRequests()!=0)
                throw new AssertionError("Failed to propagate the strongest worker exception",actual);
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length==0) args="fork forkReversed steal stealReversed".split(" ");
        for (String mode : args) run(mode);
    }
}
