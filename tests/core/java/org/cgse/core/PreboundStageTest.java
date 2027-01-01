// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

/** Source review of a synchronous, independently funded ACYCLIC receipt, before first admission. */
public final class PreboundStageTest {
    static void run(String mode) throws Exception {
        boolean park = mode.startsWith("park");
        boolean cancel = mode.endsWith("Active") || mode.endsWith("Root");
        var memory = new PlanningMemory(32L << 20);
        var root = new PlanningBudget(0, 1_000_000, 1_000_000, 0, 32L << 20,
                () -> false, System::nanoTime).memory(memory);
        var make = new GraphRecipe<>("make","make",List.of(new GraphRecipe.Slot<>("raw",1)),Map.of("T",1L));
        var request = new RequestPlanningWork<>(new GraphCompiler<>(List.of(make)), "T",1,Map.of(),Set.of(),null,
                false,false,"REPORT_MISSING_ITEMS",CatalystPolicy.MINIMAL,true,false,root,()->false,ignored -> {});
        var saved = request.limited(new PlanningBudget.Exhausted());
        var stage = request.activeBudget();
        if (stage == root || !request.fallbackMode() || !saved.status().conditionalPreview() || !saved.missing().equals(Map.of("raw",1L)))
            throw new AssertionError("no ACYCLIC receipt");
        PlanVerifier.verify(saved.fundedForVerification());
        var resume = new CompletableFuture<Void>();
        var entered = new AtomicInteger();
        var host = new PlanningScheduler.Work<GraphPlan<String>>() {
            public PlanningBudget activeBudget() { return stage; }
            public boolean advance(PlanningScheduler.Slice slice) {
                if (slice.budget()!=stage) throw new AssertionError("lost phase");
                return entered.incrementAndGet()!=1;
            }
            public CompletableFuture<?> waitingFor() { return resume; }
            public GraphPlan<String> result() { return saved; }
            public void close() { request.close(); }
        };
        if (mode.endsWith("Root")) root.cancel();
        if (mode.endsWith("Active")) stage.cancel();
        if (mode.endsWith("Other")) root.independentSolve(()->false).cancel();
        try (var scheduler = new PlanningScheduler(1, 2, 16, 1_000_000L)) {
            var outcome = scheduler.submit(park ? host : request, root);
            scheduler.submit(new PlanningScheduler.Work<Integer>() {
                public boolean advance(PlanningScheduler.Slice slice) { return true; }
                public Integer result() { return 1; }
            }, new PlanningBudget(0, 100, ()->false)).get(5, TimeUnit.SECONDS);
            if (mode.endsWith("Sibling")) root.independentSolve(() -> false).cancel();
            boolean done = outcome.isDone();
            resume.complete(null);
            Throwable failure = null;
            GraphPlan<String> result = null;
            try { result = outcome.get(5, TimeUnit.SECONDS); }
            catch (ExecutionException | CancellationException ex) { failure = PlanRetention.cause(ex); }
            if ((cancel ? !done || !(failure instanceof CancellationException) || result!=null || entered.get()!=0 :
                    failure!=null || result!=saved || park && (done || entered.get()!=2)) ||
                    memory.used()!=0 || stage.reservedBytes()!=0 || root.reservedBytes()!=0 || scheduler.pendingRequests()!=0)
                throw new AssertionError("pre-admission stop lost or wrong scope", failure);
        } finally { resume.complete(null); }
    }
    public static void main(String[] args) throws Exception {
        for (var mode : args.length == 0 ?
                "paidOk paidRoot paidActive paidOther parkOk parkRoot parkActive parkOther parkSibling".split(" ") : args)
            run(mode);
    }
}
