// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.LongSupplier;

/** An optional hook and a task admission may both consult Future.get().
 * Rewrap its checked ExecutionException in CompletionException, as an
 * asynchronous adapter would. Do not manufacture any work or graph result. */
public final class NestedWorkerSignalTest {
    private static final class Fatal extends Error {}
    private static final class Probe extends IllegalStateException {}

    private static final class Clock implements LongSupplier {
        final String mode;
        volatile boolean fired;
        RequestPlanningWork<String> owner;
        Clock(String mode) { this.mode = mode; }

        private void fail() {
            if (fired) return;
            fired = true;
            var query = new FutureTask<Void>(() -> {
                if (mode.endsWith("Cancel")) throw new CancellationException("request");
                if (mode.endsWith("Fatal")) throw new Fatal();
                if (mode.endsWith("Limit")) throw new PlanningBudget.Exhausted(PlanningStatus.Stop.SEARCH_LIMIT);
                throw new Probe();
            });
            // The task is completed synchronously to avoid timing-dependent tests.
            query.run();
            try { query.get(); }
            catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new AssertionError(interrupted);
            } catch (ExecutionException failure) {
                if (mode.startsWith("direct")) throw new CompletionException(failure.getCause());
                throw new CompletionException(failure);
            }
            throw new AssertionError("No worker fault");
        }

        @Override public long getAsLong() {
            if (fired || mode.contains("Report")) return 1;
            if (owner != null && (mode.contains("First") || owner.latest().plan() != null)) fail();
            return 1;
        }
    }

    private static void test(String mode) throws Exception {
        var hook = new Clock(mode);
        var pool = new PlanningMemory(32L<<20);
        var b = new PlanningBudget(1,1_000_000,1_000_000,8192,32L<<20,()->false,hook).memory(pool);
        var make = new GraphRecipe<>("P","P",List.of(new GraphRecipe.Slot<>("raw",1)),Map.of("T",1L));
        var c = new GraphCompiler<>(List.of(make));
        boolean report = mode.contains("Report");
        boolean early = mode.contains("First");
        var r = new RequestPlanningWork<>(c, "T",1,Map.of("raw",1L),Set.of(),null,false,false,
                "REPORT_MISSING_ITEMS",CatalystPolicy.MINIMAL,true,false,b,()->false,notice->{
                    if (report) hook.fail();
                });
        hook.owner = r;
        try {
            GraphPlan<String> plan;
            if (report) plan = r.limited(new PlanningBudget.Exhausted(PlanningStatus.Stop.SEARCH_LIMIT));
            else try (var scheduler = new PlanningScheduler(1,1,16,1_000_000)) {
                plan = scheduler.submit(r,b).get(10,TimeUnit.SECONDS);
            }
            if (!hook.fired) throw new AssertionError("Trigger missed");
            if (mode.endsWith("Cancel") || mode.endsWith("Fatal")) throw new AssertionError("Hard signal was suppressed");
            if (early && !mode.endsWith("Limit")) throw new AssertionError("Pre-payment failure ignored");
            if (r.fallbackMode() != (report || early) || !plan.status().executable() || plan.amount()!=1 ||
                    !plan.initialExact().equals(Map.of("raw",BigInteger.ONE)))
                throw new AssertionError("Lost funded witness");
            if (early && (r.attempts().primary().status().stop() != PlanningStatus.Stop.SEARCH_LIMIT ||
                    r.attempts().primary().status().originalInfeasible()))
                throw new AssertionError("Misclassified admission stop");
            PlanVerifier.verify(plan);
        } catch (Throwable fault) {
            Throwable cause = fault;
            while ((cause instanceof CompletionException || cause instanceof ExecutionException) &&
                    cause.getCause()!=null) cause=cause.getCause();
            if (hook.fired && mode.endsWith("Cancel") && cause instanceof CancellationException) return;
            if (hook.fired && mode.endsWith("Fatal") && cause instanceof Fatal) return;
            if (hook.fired && early && mode.endsWith("Probe") && cause instanceof Probe) return;
            throw fault;
        } finally {
            r.close();
            b.closeMemory();
            if (pool.used()!=0 || b.reservedBytes()!=0 || c.cacheMetrics().activeSearches()!=0)
                throw new AssertionError("Unbalanced retirement");
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 0) {
            for (String wrap : List.of("direct", "get"))
                for (String stage : List.of("Report", "Clock", "First"))
                    for (String signal : List.of("Fatal", "Cancel", "Probe", "Limit"))
                        test(wrap + stage + signal);
        }
        for (String mode : args) test(mode);
    }
}
