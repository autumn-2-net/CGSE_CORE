// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;

/** Two unequal arms share each split lot, and all cells share one catalyst stock. */
public final class NextForkJoinTest {
    private static final long WORK = 60_000_000;

    public static void main(String[] args) {
        exercise(1, false);
        exercise(137, true);
        exercise(1_000_003, false);
        proposal(recipes(), 5, Map.of("tool", 1L, "ore", 40L), false);
        proposal(recipes(), 5, Map.of("tool", 2L, "ore", 39L), false);
        fallback();
        lifecycle();
        System.out.println("Fork/join inventory, repetitions, domain and resource checks passed");
    }

    private static void check(boolean ok, String detail) {
        if (!ok) throw new AssertionError(detail);
    }

    private static PlanningBudget budget(AtomicBoolean stop) {
        return new PlanningBudget(0, WORK, WORK, 8192, 256L << 20, stop::get, System::nanoTime);
    }

    private static GraphRecipe<String> rule(String id, Map<String, Long> inputs, Map<String, Long> outputs) {
        return new GraphRecipe<>(id, id, inputs.entrySet().stream().map(e ->
                new GraphRecipe.Slot<>(e.getKey(), e.getValue())).toList(), outputs);
    }

    private static List<GraphRecipe<String>> recipes() {
        var result = new ArrayList<GraphRecipe<String>>();
        var tail = new LinkedHashMap<String, Long>();
        for (int i = 0; i < 4; i++) {
            String l = "l" + i, r = "r" + i;
            result.add(rule("open" + i, Map.of("tool", 1L, "ore", 1L), Map.of(l, 3L, r, 2L)));
            for (int j = 0; j < i; j++) {
                result.add(rule(l, Map.of(l, 2L), Map.of(l + "x", 2L)));
                l += "x";
            }
            for (int j = i; j < 4; j++) {
                result.add(rule(r, Map.of(r, 3L), Map.of(r + "y", 3L)));
                r += "y";
            }
            // Four left units require two lots. The right path needs only
            // three units, also supplied by the same two lots.
            result.add(rule("close" + i, Map.of(l, 4L, r, 3L), Map.of("tool", 2L, "d" + i, 2L)));
            tail.put("d" + i, 2L);
        }
        result.add(rule("finish", tail, Map.of("target", 1L)));
        return result;
    }

    private static void exercise(long times, boolean reverse) {
        var recipes = recipes();
        if (reverse) Collections.reverse(recipes);
        var stock = Map.of("tool", 2L, "ore", 8L * times);
        proposal(recipes, times, stock, true);
        var b = budget(new AtomicBoolean());
        try (var search = new IntegerCountSearch<>(new GraphCompiler<>(recipes), "target", times, stock,
                Map.of(), Set.of(), Set.of(), false, true, b, 0)) {
            while (!search.step()) {}
            var p = search.result();
            check(p != null && p.status().executable() && p.missingExact().isEmpty(), "Unfunded plan");
            PlanVerifier.verify(p);
            var summary = SequenceSummary.of(p.steps(), index(recipes));
            for (var e : summary.required().entrySet())
                check(e.getValue().compareTo(BigInteger.valueOf(stock.getOrDefault(e.getKey(), 0L))) <= 0, "Startup");
            check(summary.delta("target").equals(BigInteger.valueOf(times)), "Target");
            check(summary.delta("tool").signum() == 0 && summary.delta("ore").equals(BigInteger.valueOf(-8 * times)),
                    "Return or fuel");
            check(p.patternTimesExact().get("open1").equals(BigInteger.valueOf(2 * times)), "Split");
            check(p.patternTimesExact().get("l1").equals(BigInteger.valueOf(2 * times)), "Left");
            check(p.patternTimesExact().get("r1").equals(BigInteger.valueOf(times)), "Right");
            System.out.println("amount=" + times + " reverse=" + reverse + " work=" + b.searchWork());
        }
        check(b.reservedBytes() == 0, "Assembly leaked");
    }

    // Check the constructive algorithm independently of which solver wins the order.
    private static void proposal(List<GraphRecipe<String>> recipes, long times, Map<String, Long> stock,
                                 boolean complete) {
        var b = budget(new AtomicBoolean());
        b.enableAlgorithmMetrics();
        try (var scope = b.algorithm("count_suffix");
             var model = RecipeCountModel.forShell(recipes, Map.of("target", BigInteger.valueOf(times)), stock, Set.of(), b);
             var suffix = CountShellProjectionTest.compile(model, "target");
             var work = CountForkJoin.create(model, suffix)) {
            check(work != null, "Expected a catalyst proposal");
            while (!work.step()) check(work.counts() == null && work.witness() == null, "Partial fork escaped");
            check((work.witness() != null) == complete, "Incorrectly funded fork/join");
            if (complete) {
                CountShellTransferTest.joint(b, work, "count_suffix");
                HistoricalFixtures.verify(new HistoricalFixtures.Fixture("fork", recipes, stock, "target", times, false),
                        HistoricalFixtures.summary(work.witness(), index(recipes)));
                var counts = PlanCountComputation.of(work.witness());
                for (int i = 0; i < recipes.size(); i++)
                    check(counts.getOrDefault(recipes.get(i).id(), BigInteger.ZERO).equals(work.counts()[i]),
                            "Count mismatch " + i);
            }
        }
        check(b.reservedBytes() == 0, "Proposal leaked");
    }

    private static Map<String, GraphRecipe<String>> index(List<GraphRecipe<String>> recipes) {
        var bindings = new LinkedHashMap<String, GraphRecipe<String>>();
        recipes.forEach(r -> bindings.put(r.id(), r));
        return bindings;
    }

    private static void fallback() {
        // One stocked fork output excludes this cell from the index. The
        // original model still owns all choices after three tentative words.
        var stock = Map.of("tool", 2L, "ore", 8L, "l0", 1L);
        proposal(recipes(), 1, stock, false);
        var b = budget(new AtomicBoolean());
        try (var search = new IntegerCountSearch<>(new GraphCompiler<>(recipes()), "target", 1, stock,
                Map.of(), Set.of(), Set.of(), false, true, b, 0)) {
            while (!search.step()) {}
            var p = search.result();
            check(p != null && p.status().executable() && p.missingExact().isEmpty(), "Original search lost");
            PlanVerifier.verify(p);
            PlanVerifier.verifyRuntimeInventory(p);
            p.initialExact().forEach((key, amount) -> check(amount.compareTo(
                    BigInteger.valueOf(stock.getOrDefault(key, 0L))) <= 0, "Overdrawn " + key));
        }
        check(b.reservedBytes() == 0, "Fallback leaked");
    }

    private static void lifecycle() {
        for (int i = 0; i < 3; i++) {
            AtomicBoolean stop = new AtomicBoolean();
            var b = budget(stop);
            if (i == 0) b.proofJournal(new CountProof.Journal(1L << 20));
            try (var model = RecipeCountModel.forShell(recipes(), Map.of("target", BigInteger.ONE),
                    Map.of("tool", 2L, "ore", 8L), Set.of(), b)) {
                if (i == 1) model.graphMode = GraphMode.ACYCLIC;
                try (var suffix = CountShellProjectionTest.compile(model, "target")) {
                    if (i < 2) {
                        if (i == 0) check(suffix.targetPeeled() && suffix.possibleForkJoin(), "Missing fork/join structure");
                        try (var work = CountForkJoin.create(model, suffix)) {
                            check(work == null, i == 0 ? "Fork/join entered proof export" : "Fork/join entered ACYCLIC");
                        }
                    } else {
                        long free = b.availableBytes();
                        check(b.tryReserve(free), "Could not hold memory");
                        try { check(CountForkJoin.create(model, suffix) == null, "Memory limit"); }
                        finally { b.release(free); }
                        try (var work = CountForkJoin.create(model, suffix)) {
                            check(work != null && !work.step(), "No indexing");
                            stop.set(true);
                            try { work.step(); throw new AssertionError("Cancellation ignored"); }
                            catch (CancellationException expected) { /* expected */ }
                        }
                    }
                }
            }
            check(b.reservedBytes() == 0, "Resource leak");
        }
    }
}
