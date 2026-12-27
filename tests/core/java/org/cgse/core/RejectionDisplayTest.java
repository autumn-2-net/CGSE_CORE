// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.*;

/** A rejected wrapper must not change the active graph's display ownership. */
public final class RejectionDisplayTest {
    static PlanningBudget budget(boolean next) {
        return new PlanningBudget(0, 1_000_000, 1_000_000, 8192, 64L << 20,
                () -> false, System::nanoTime, next);
    }
    static final List<GraphRecipe<String>> ROWS = List.of(
            new GraphRecipe<>("make", "make", List.of(new GraphRecipe.Slot<>("A", 1),
                    new GraphRecipe.Slot<>("feed", 1)), Map.of("B", 1L)),
            new GraphRecipe<>("return", "return", List.of(new GraphRecipe.Slot<>("B", 1)), Map.of("A", 2L)),
            new GraphRecipe<>("finish", "finish", List.of(new GraphRecipe.Slot<>("A", 10)), Map.of("G", 1L)),
            new GraphRecipe<>("fuel", "fuel", List.of(new GraphRecipe.Slot<>("ore", 1)), Map.of("feed", 2L)));

    static void run(String arg) throws Exception {
        String mode = arg.replace("old", "");
        boolean next = !arg.endsWith("old");
        var b = budget(next);
        var compiler = new GraphCompiler<>(ROWS);
        var graph = new GraphPlanningWork<>(compiler, "G", 1, Map.of(), false, true, b)
                .catalysts(CatalystPolicy.MINIMAL);
        var entered = new CompletableFuture<Void>();
        var release = new CompletableFuture<Void>();
        var blocker = new PlanningScheduler.Work<Integer>() {
            public boolean advance(PlanningScheduler.Slice s) {
                entered.complete(null);
                try { release.get(10, TimeUnit.SECONDS); }
                catch (Exception failure) { throw new AssertionError(failure); }
                return true;
            }
            public Integer result() { return 1; }
        };
        try (var scheduler = new PlanningScheduler(1, 2, 32, 10_000_000L)) {
            var holding = scheduler.submit(blocker, budget(next));
            try {
                entered.get(5, TimeUnit.SECONDS);
                var owner = scheduler.submit(graph, b);
                if (!mode.equals("alone")) {
                    Throwable refusal = null;
                    try {
                        var policy = mode.equals("minimal") ? CatalystPolicy.MINIMAL : new CatalystPolicy(16, 10);
                        var wrapper = new CatalystPlanningWork<String>(policy, b, ignored -> graph);
                        scheduler.submit(wrapper, b).get(5, TimeUnit.SECONDS);
                    } catch (IllegalStateException | IllegalArgumentException | ExecutionException failure) {
                        refusal = PlanRetention.cause(failure);
                    }
                    if (!(refusal instanceof IllegalStateException || refusal instanceof IllegalArgumentException))
                        throw new AssertionError("wrong duplicate disposition", refusal);
                }
                if (owner.isDone() || compiler.cacheMetrics().activeSearches() != 1 || b.nodes() != 0)
                    throw new AssertionError("owner changed before release");
                release.complete(null);
                holding.get(5, TimeUnit.SECONDS);
                var answer = owner.get(5, TimeUnit.SECONDS);
                PlanVerifier.verify(answer.fundedForVerification());
                for (var choice : answer.alternatives()) PlanVerifier.verify(choice.fundedForVerification());
                if (!answer.missingExact().equals(Map.of("B", BigInteger.valueOf(5))) ||
                        answer.refillCycles().size() != 1 || answer.alternatives().size() != 2 ||
                        answer.missingBoundary("B").source() != GraphPlan.MissingSource.CYCLE_BOUNDARY ||
                        b.reservedBytes() != 0 || compiler.cacheMetrics().activeSearches() != 0)
                    throw new AssertionError("queued owner lost its refill display");
            } finally { release.complete(null); }
        }
    }
    public static void main(String[] args) throws Exception {
        if (args.length == 0) args = "alone minimal parallel aloneold minimalold parallelold".split(" ");
        for (String arg : args) run(arg);
    }
}
