// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/** Explicit cancellation of the public, active ACYCLIC account. No ledger alias submission. */
public final class ActiveAttemptCancelTest {
    static void fence(PlanningScheduler scheduler) throws Exception {
        scheduler.submit(new PlanningScheduler.Work<Integer>() {
            public boolean advance(PlanningScheduler.Slice slice) { return true; }
            public Integer result() { return 1; }
        }, new PlanningBudget(0, 100, () -> false)).get(5, TimeUnit.SECONDS);
    }

    static void run(String mode) throws Exception {
        boolean control = mode.endsWith("Ok"), useRoot = mode.endsWith("Root");
        boolean direct = mode.startsWith("direct"), real = mode.startsWith("real");
        boolean publish = direct || real;
        var pool = new PlanningMemory(32L << 20);
        var root = new PlanningBudget(0, 1_000_000, 1_000_000, 0, 32L << 20,
                () -> false, System::nanoTime, !mode.contains("Old")).memory(pool);
        var recipe = new GraphRecipe<>("make","make",List.of(new GraphRecipe.Slot<>("raw",1)),Map.of("T",1L));
        var owner = new AtomicReference<RequestPlanningWork<String>>();
        var reports = new AtomicInteger();
        var request = new RequestPlanningWork<>(new GraphCompiler<>(List.of(recipe)), "T", 1, Map.of(), Set.of(),
                null, false, false, "REPORT_MISSING_ITEMS", CatalystPolicy.MINIMAL, true, false, root, () -> false,
                ignored -> {
                    if (reports.incrementAndGet() != 1) throw new AssertionError("report replay");
                    var stage = owner.get().activeBudget();
                    if (stage == root) throw new AssertionError("FULL not replaced");
                    if (publish && !control) (useRoot ? root : stage).cancel();
                });
        owner.set(request);
        var reviewing = new CompletableFuture<PlanningBudget>();
        var resume = new CompletableFuture<Void>();
        var closed = new AtomicInteger();
        var host = new PlanningScheduler.Work<GraphPlan<String>>() {
            GraphPlan<String> saved;
            public PlanningBudget activeBudget() { return request.activeBudget(); }
            public boolean advance(PlanningScheduler.Slice slice) {
                if (saved == null) {
                    saved = request.limited(new PlanningBudget.Exhausted());
                    verify(saved);
                    // A stage can be created and parked within one slice.
                    if (mode.startsWith("switch")) {
                        activeBudget().reserve(32);
                        reviewing.complete(activeBudget());
                    }
                    return false;
                }
                if (slice.budget() != activeBudget() || slice.budget() == root) throw new AssertionError("lost stage");
                if (!reviewing.isDone()) {
                    slice.budget().reserve(32);
                    reviewing.complete(slice.budget());
                    return false;
                }
                return true; // a receipt need not pay another search unit
            }
            public CompletableFuture<?> waitingFor() { return reviewing.isDone() ? resume : null; }
            public GraphPlan<String> result() {
                if (!control && mode.startsWith("review")) (useRoot ? root : activeBudget()).cancel();
                return saved;
            }
            public void close() {
                closed.incrementAndGet();
                if (reviewing.isDone()) activeBudget().release(32);
                request.close();
            }
        };
        try (var scheduler = new PlanningScheduler(1, 2, 16, 1_000_000L)) {
            Throwable failure = null;
            GraphPlan<String> received = null;
            boolean settled = true;
            if (direct) {
                try { received = request.limited(new PlanningBudget.Exhausted()); }
                catch (RuntimeException ex) { failure = PlanRetention.cause(ex); }
                finally { request.close(); root.closeMemory(); }
            } else {
                if (real) root.charge(1_000_000);
                var outcome = scheduler.submit(real ? request : host, root);
                if (!real) {
                    var account = reviewing.get(5, TimeUnit.SECONDS);
                    fence(scheduler); // host parked and timing scope unpinned
                    if (outcome.isDone() || pool.used() < 32) throw new AssertionError("not parked");
                    if ((mode.startsWith("park") || mode.startsWith("switch")) && !control) {
                        (useRoot ? root : account).cancel();
                        fence(scheduler);
                        settled = outcome.isDone();
                    }
                    resume.complete(null); // only to allow bounded cleanup on an unfixed build
                }
                try { received = outcome.get(5, TimeUnit.SECONDS); }
                catch (ExecutionException | CancellationException ex) { failure = PlanRetention.cause(ex); }
            }
            if (control) verify(received);
            if (!settled || reports.get()!=1 || (control ? failure!=null :
                    !(failure instanceof CancellationException) || received!=null) ||
                    (!publish && closed.get()!=1) || scheduler.pendingRequests()!=0 || root.reservedBytes()!=0 ||
                    request.activeBudget().reservedBytes()!=0 || pool.used()!=0)
                throw new AssertionError("lost active cancellation or ownership", failure);
        } finally { resume.complete(null); }
    }
    static void verify(GraphPlan<String> plan) {
        if (plan==null || !plan.conditionalPreview() || !plan.missing().equals(Map.of("raw",1L)))
            throw new AssertionError("no ACYCLIC receipt");
        PlanVerifier.verify(new GraphPlan<>(plan.target(), plan.amount(), plan.preserveSeeds(), plan.steps(),
                plan.recipes(), plan.initialExact(), plan.seeds(), Map.of(), GraphPlan.Result.FEASIBLE,0,0));
    }
    public static void main(String[] args) throws Exception {
        if (args.length!=0) for (var mode : args) run(mode);
        else for (var when : List.of("direct","real","park","review","switch"))
            for (var variant : List.of("","Old"))
                for (var cancel : List.of("Ok","Root","Active")) run(when+variant+cancel);
    }
}
