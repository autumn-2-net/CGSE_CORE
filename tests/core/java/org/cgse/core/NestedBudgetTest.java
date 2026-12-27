// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

/** A graph already queued by its owner must survive another catalyst factory returning it. */
public final class NestedBudgetTest {
    static PlanningBudget budget(boolean next) {
        return new PlanningBudget(0, 1_000_000, 1_000_000, 8192, 64L << 20,
                () -> false, System::nanoTime, next);
    }

    static GraphPlanningWork<String> graph(GraphCompiler<String> compiler, PlanningBudget owner,
                                            CatalystPolicy p, boolean late) {
        return new GraphPlanningWork<>(compiler, "C", late ? 100 : 1, Map.of("C", 1L, "R", 105L),
                late, true, owner).catalysts(p);
    }

    static void run(String arg) throws Exception {
        String mode = arg.replace("old", "");
        boolean next = !arg.endsWith("old"), full = mode.equals("full") || mode.equals("fullControl");
        boolean fresh = mode.contains("resh"), control = mode.endsWith("Control"), late = mode.startsWith("late");
        var real = budget(next);
        var declared = control ? real : budget(next);
        var growth = new GraphRecipe<>("grow", "grow", List.of(
                new GraphRecipe.Slot<>("C", 1), new GraphRecipe.Slot<>("R", 1)), Map.of("C", 2L));
        var rules = List.of(growth);
        var compiler = new GraphCompiler<>(rules);
        var ours = new GraphCompiler<>(rules);
        var original = graph(compiler, real, late ? new CatalystPolicy(16, 0) : CatalystPolicy.MINIMAL, late);
        var entered = new CompletableFuture<Void>();
        var release = new CompletableFuture<Void>();
        var calls = new AtomicInteger();
        var blocker = new PlanningScheduler.Work<Integer>() {
            public boolean advance(PlanningScheduler.Slice s) {
                entered.complete(null);
                try { release.get(10, TimeUnit.SECONDS); }
                catch (Exception failure) { throw new AssertionError(failure); }
                return true;
            }
            public Integer result() { return 1; }
        };
        try (var first = new PlanningScheduler(1, 2, 32, 10_000_000L);
             var other = new PlanningScheduler(1, 1, 32, 10_000_000L)) {
            var holding = first.submit(blocker, budget(next));
            try {
                entered.get(5, TimeUnit.SECONDS);
                var owner = first.submit(original, real);
                long before = real.nodes();
                if (owner.isDone() || compiler.cacheMetrics().activeSearches() != 1)
                    throw new AssertionError("owner never queued");
                Throwable denial = null;
                GraphPlan<String> guest = null;
                try {
                    var wrapper = new CatalystPlanningWork<String>(
                            late ? new CatalystPolicy(16, 10) : CatalystPolicy.MINIMAL, declared,
                            p -> calls.incrementAndGet() == (late ? 2 : 1) && !fresh
                                    ? original : graph(ours, declared, p, late));
                    guest = (full ? first : other).submit(wrapper, declared).get(5, TimeUnit.SECONDS);
                } catch (IllegalStateException | IllegalArgumentException | ExecutionException failure) {
                    denial = PlanRetention.cause(failure);
                }
                long active = compiler.cacheMetrics().activeSearches(), charged = real.nodes() - before;
                boolean pending = !owner.isDone();
                release.complete(null);
                holding.get(5, TimeUnit.SECONDS);
                var answer = owner.get(5, TimeUnit.SECONDS);
                if (!answer.feasible()) throw new AssertionError(answer.result());
                PlanVerifier.verify(answer);
                PlanVerifier.verifyRuntimeInventory(answer);
                if (calls.get() < (late ? 2 : 1)) throw new AssertionError("trial not reached");
                if (fresh) {
                    if (denial != null || guest == null || !guest.feasible()) throw new AssertionError("fresh request", denial);
                    PlanVerifier.verify(guest);
                    PlanVerifier.verifyRuntimeInventory(guest);
                } else if (!late && !(denial instanceof IllegalArgumentException || denial instanceof IllegalStateException)) {
                    throw new AssertionError("nested ownership not rejected", denial);
                }
                // In refinement, an independent earlier answer may be retained instead of throwing.
                if (active != 1 || charged != 0 || !pending || compiler.cacheMetrics().activeSearches() != 0
                        || ours.cacheMetrics().activeSearches() != 0 || real.reservedBytes() != 0 || declared.reservedBytes() != 0)
                    throw new AssertionError("other request changed owner state");
            } finally { release.complete(null); }
        } finally {
            release.complete(null);
            original.close();
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 0)
            args = "fresh lateFresh sameControl fullControl other full late otherold fullold lateold".split(" ");
        for (String arg : args) run(arg);
    }
}
