// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

/** Erroneous duplicate submission of the budget in use by an ACYCLIC preview review. */
public final class ActiveAttemptAliasTest {
    private static void run(String mode) throws Exception {
        boolean fresh = mode.equals("fresh");
        boolean primary = mode.equals("primary");
        boolean sharedScheduler = mode.equals("same");
        var pool = new PlanningMemory(32L << 20);
        var root = new PlanningBudget(0, 1_000_000, () -> false);
        if (!mode.equals("noPool")) root.memory(pool);
        var recipe = new GraphRecipe<>("make", "make", List.of(new GraphRecipe.Slot<>("raw", 1)), Map.of("T", 1L));
        var request = new RequestPlanningWork<>(new GraphCompiler<>(List.of(recipe)), "T", 1,
                Map.of(), Set.of(), null, false, false, "REPORT_MISSING_ITEMS", CatalystPolicy.MINIMAL,
                true, false, root, () -> false, ignored -> {});
        var reviewing = new CompletableFuture<PlanningBudget>();
        var resume = new CompletableFuture<Void>();
        var intrusions = new AtomicInteger();
        var closes = new AtomicInteger();
        var host = new PlanningScheduler.Work<GraphPlan<String>>() {
            GraphPlan<String> saved;
            public PlanningBudget activeBudget() { return request.activeBudget(); }
            public boolean advance(PlanningScheduler.Slice slice) {
                if (saved == null) {
                    saved = request.limited(new PlanningBudget.Exhausted());
                    if (!request.fallbackMode() || !saved.status().conditionalPreview() || !saved.missing().equals(Map.of("raw", 1L)))
                        throw new AssertionError("no ACYCLIC receipt");
                    PlanVerifier.verify(new GraphPlan<>(saved.target(), saved.amount(), saved.preserveSeeds(), saved.steps(),
                            saved.recipes(), saved.initialExact(), saved.seeds(), Map.of(), PlanningStatus.funded(), 0, 0));
                    return false;
                }
                if (slice.budget() == root || slice.budget() != request.activeBudget()) throw new AssertionError("wrong phase");
                if (!reviewing.isDone()) {
                    slice.budget().reserve(32);
                    reviewing.complete(slice.budget());
                    return false;
                }
                slice.budget().compilationCharge(1);
                return true;
            }
            public CompletableFuture<?> waitingFor() { return reviewing.isDone() ? resume : null; }
            public GraphPlan<String> result() { return saved; }
            public void close() {
                closes.incrementAndGet();
                if (reviewing.isDone()) request.activeBudget().release(32);
                request.close();
            }
        };
        try (var main = new PlanningScheduler(1, 2, 16, 1_000_000L);
             var other = new PlanningScheduler(1, 1, 16, 1_000_000L)) {
            var outcome = main.submit(host, root);
            var active = reviewing.get(5, TimeUnit.SECONDS);
            var candidate = primary ? root : fresh ? new PlanningBudget(0, 100, () -> false).memory(pool) : active;
            Throwable duplicate = null;
            try {
                var extra = (sharedScheduler ? main : other).submit(new PlanningScheduler.Work<Integer>() {
                    public boolean advance(PlanningScheduler.Slice slice) {
                        intrusions.incrementAndGet();
                        slice.budget().cancel();
                        return true;
                    }
                    public Integer result() { return 1; }
                }, candidate);
                extra.get(5, TimeUnit.SECONDS);
            } catch (ExecutionException | IllegalStateException failure) {
                duplicate = PlanRetention.cause(failure);
            } finally { resume.complete(null); }
            Throwable failure = null;
            GraphPlan<String> received = null;
            try { received = outcome.get(5, TimeUnit.SECONDS); }
            catch (CancellationException | ExecutionException stopped) { failure = PlanRetention.cause(stopped); }
            System.out.println(mode + " duplicate=" + duplicate + " entered=" + intrusions +
                    " original=" + failure + " held=" + pool.used() + " closes=" + closes);
            if ((fresh ? !(duplicate instanceof CancellationException) : !(duplicate instanceof IllegalStateException)) ||
                    intrusions.get() != (fresh ? 1 : 0) || failure != null || received != host.saved || closes.get() != 1 ||
                    main.pendingRequests() != 0 || other.pendingRequests() != 0 || active.reservedBytes() != 0 ||
                    root.reservedBytes() != 0 || pool.used() != 0) throw new AssertionError("ownership crossed requests", failure);
        } finally { resume.complete(null); }
    }
    public static void main(String[] args) throws Exception {
        if (args.length == 0) args = "primary fresh same other noPool".split(" ");
        for (String mode : args) run(mode);
    }
}
