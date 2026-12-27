// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;

/** Root handoff after a paid event but before the next owner turn. */
public final class GraphResultRetentionTest {
    private static Object field(Object owner, String name, Object... value) throws Exception {
        var f = owner.getClass().getDeclaredField(name);
        f.setAccessible(true);
        if (value.length != 0) f.set(owner, value[0]);
        return f.get(owner);
    }

    private static GraphRecipe<String> producer(String input) {
        return new GraphRecipe<>(input, input, List.of(new GraphRecipe.Slot<>(input, 1)), Map.of("T", 1L));
    }

    private static GraphPlan<String> paid(GraphRecipe<String> r, Map<String,Long> stock) {
        return new GraphPlanner<>(new GraphCompiler<>(List.of(r))).plan("T", 1, stock, false, true,
                new PlanningBudget(0, 1_000_000, () -> false));
    }

    private static void trial(String mode) throws Exception {
        boolean scoped = mode.endsWith("Restricted");
        boolean archive = mode.startsWith("options");
        boolean bound = mode.startsWith("price");
        boolean seed = bound || mode.equals("quantities");
        var c = new GraphRecipe<>("catalyst", "catalyst", List.of(new GraphRecipe.Slot<>("S", 8),
                new GraphRecipe.Slot<>("R", 1)), Map.of("T", 1L, "S", 8L));
        var main = producer("A");
        var one = producer("B");
        var two = producer("C");
        var inputs = seed ? Map.of("S", 8L, "R", 1L) : Map.of("A", 1L, "B", 1L, "C", 1L);
        var b = new PlanningBudget(0, 2_000_000, 2_000_000, 8192, 64L << 20, () -> false, System::nanoTime, true);
        var compiler = new GraphCompiler<>(seed ? List.of(c) : List.of(main, one, two));
        var work = new GraphPlanningWork<>(compiler, "T", 1, inputs, Set.of(), Map.of(), seed, true, b,
                scoped ? GraphMode.ACYCLIC : GraphMode.FULL);
        try {
            work.catalysts(CatalystPolicy.MINIMAL);
            if (archive) {
                var p = paid(main, inputs).withAlternatives(List.of(paid(one, inputs), paid(two, inputs)));
                field(work, "domainPrepared", true);
                field(work, "result", p);
                field(work, "productionVerified", p);
                List<?> options;
                do {
                    if (work.step()) throw new AssertionError("missed archive boundary");
                    options = (List<?>) field(work, "finalApprovedAlternatives");
                } while (options == null || options.isEmpty());
                if (options.size() != 1) throw new AssertionError("not the first accepted option");
            } else if (seed) {
                while (field(work,"seedOptimization") == null) {
                    if (work.step()) throw new AssertionError("no seed optimization " + b.diagnostics());
                }
                var portfolio = (SeedPortfolio<?>) field(work, "seedOptimization");
                while (true) {
                    boolean done = portfolio.step();
                    var proof = portfolio.result().seedOptimality();
                    if (proof != null && proof.cardinalityProven() && proof.quantitiesParetoProven() != bound) break;
                    if (done) throw new AssertionError("missed optimization checkpoint " + proof + " " + b.diagnostics());
                }
            } else {
                while (!work.step()) {}
                if (!work.result().feasible()) throw new AssertionError("original result");
            }
            var stop = new PlanningBudget.Exhausted(PlanningBudget.Limit.SEARCH_LIMIT);
            b.charge(b.remainingWork());
            long before = b.nodes();
            var answer = work.limited(stop);
            if (!answer.feasible()) throw new AssertionError("lost funded result");
            PlanVerifier.verify(answer);
            if (archive && (answer.alternatives().size() != 1 || !answer.alternatives().get(0).recipes().containsKey("B")))
                throw new AssertionError("lost approved prefix or included pending suffix");
            for (var option : answer.alternatives()) PlanVerifier.verify(option);
            if (seed && (answer.seedOptimality() == null || !answer.seedOptimality().cardinalityProven() ||
                    answer.seedOptimality().quantitiesParetoProven() == bound))
                throw new AssertionError("lost or widened a seed certificate: " + answer.seedOptimality());
            var second = work.limited(new PlanningBudget.Exhausted(PlanningBudget.Limit.MEMORY_LIMIT));
            if (answer != second || work.result() != answer || !work.step() || b.nodes() != before)
                throw new AssertionError("terminal answer recomputed, charged, or changed on reread");
        } finally { work.close(); }
        if (b.reservedBytes() != 0 || compiler.cacheMetrics().activeSearches() != 0) throw new AssertionError("leak");
    }

    public static void main(String[] args) throws Exception {
        for (String mode : args.length == 0 ? new String[]{"options", "optionsRestricted", "price",
                "quantities", "finished", "finishedRestricted"} : args) trial(mode);
    }
}
