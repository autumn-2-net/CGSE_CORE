// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;

/** Finite reordering must repay final seeds, reduce the whole bill and survive interruption. */
public final class RefillReschedulingTest {
    private static final List<GraphRecipe<String>> RECIPES = List.of(
            recipe("make", Map.of("A", 1L, "feed", 1L), Map.of("B", 1L)),
            recipe("return", Map.of("B", 1L), Map.of("A", 2L)),
            recipe("finish", Map.of("A", 10L), Map.of("G", 1L)));
    private static final Map<String, GraphRecipe<String>> BINDINGS = new LinkedHashMap<>();
    static { RECIPES.forEach(r -> BINDINGS.put(r.id(), r)); }
    private static final Map<String, Long> STOCK = Map.of("feed", 9L);
    private static final GraphCompiler<String> COMPILER = new GraphCompiler<>(RECIPES);
    private static final GraphPlan<String> ORIGINAL = RefillWordPruningTest.literalPlan(RECIPES,
            new PlanStep.Sequence(List.of(new PlanStep.Repeat(new PlanStep.Sequence(List.of(
                    new PlanStep.Batch("return", 1), new PlanStep.Batch("make", 2))), 4),
                    new PlanStep.Batch("return", 6), new PlanStep.Batch("finish", 1))), Map.of("A", 1L), STOCK, Set.of());

    static CountPayments<String> reopen(GraphCompiler<String> compiler, GraphPlan<String> issued,
                                        Map<String, Long> stock, Set<String> excluded, PlanningBudget budget) {
        PlanVerifier.verify(issued.fundedForVerification());
        for (var other : issued.alternatives()) PlanVerifier.verify(other.fundedForVerification());
        var pay = new CountPayments<>(compiler, issued, stock, Set.of(), excluded, true, false, budget);
        pay.retainUnchanged(false);
        return pay;
    }

    public static void main(String[] args) {
        check(ORIGINAL.missing().equals(Map.of("B", 2L)), "Rounded fixture changed");
        finiteGoals();
        for (String scope : List.of("exact", "excluded", "rebound")) billedInputs(scope);
        reorder();
        var b = budget(100_000, 8L << 20);
        Map<String, Long> supportOnly = new AbstractMap<>() {
            @Override public Long get(Object k) { return STOCK.get(k); }
            @Override public boolean containsKey(Object k) { return STOCK.containsKey(k); }
            @Override public Set<Entry<String, Long>> entrySet() { throw new AssertionError("Enumerated whole inventory"); }
        };
        try (var search = reopen(COMPILER, ORIGINAL, supportOnly, Set.of(), b)) {
            while (!search.step()) {}
            var p = search.result();
            check(p.missing().equals(Map.of("B", 1L)), "Did not use the odd feed unit: " + p.missing());
            check(p.seeds().equals(Map.of("A", 1L)), "Final seed changed");
            RefillWordPruningTest.literalVerify(p, STOCK, Set.of());
            for (var option : p.alternatives()) check(!SeedPortfolio.dominates(p, option), "Retained dominated bill");
        }
        check(b.reservedBytes() == 0, "Successful search leaked");
        for (int stop : new int[]{0, 1, 2, 4, 8, 16, 32, 64, 128}) {
            b = budget(100_000, 8L << 20);
            try (var search = reopen(COMPILER, ORIGINAL, STOCK, Set.of(), b)) {
                boolean done = false;
                for (int i = 0; i < stop && !done; i++) done = search.step();
                var retained = search.result(); b.cancel();
                if (!done) {
                    try { search.step(); throw new AssertionError("Cancellation swallowed"); }
                    catch (CancellationException expected) { }
                }
                check(search.result() == retained, "Interrupted proposal published");
                RefillWordPruningTest.literalVerify(retained, STOCK, Set.of());
            }
            check(b.reservedBytes() == 0, "Cancelled search leaked at " + stop);
        }
        for (long cap : new long[]{1, 64, 1024, 8192, 16_384}) for (long bytes : new long[]{512, 2048, 8192, 32768}) {
            b = budget(cap, bytes);
            try (var search = reopen(COMPILER, ORIGINAL, STOCK, Set.of(), b)) {
                try { while (!search.step()) {} }
                catch (PlanningBudget.Exhausted exhausted) {
                    if (exhausted.limit() != PlanningStatus.Stop.SEARCH_LIMIT && exhausted.limit() != PlanningStatus.Stop.MEMORY_LIMIT) throw exhausted;
                }
                var p = search.result();
                check(p.missing().getOrDefault("B", 0L) <= 2 && !p.missing().containsKey("feed"), "Limit fabricated purchases");
                RefillWordPruningTest.literalVerify(p, STOCK, Set.of());
            }
            check(b.reservedBytes() == 0, "Limited search leaked: " + cap + "/" + bytes);
        }
        System.out.println("RefillReschedulingTest PASS: finite bills, goal reserves, literal execution, cancellation and limits");
    }
    private static void billedInputs(String scope) {
        var inputs = new LinkedHashMap<String, Long>();
        inputs.put("tool", 1L);
        for (int i = 1; i <= 5; i++) inputs.put("R" + i, 2L);
        var outputs = Map.of("tool", 1L, "G", 1L);
        var old = recipe("old", inputs, outputs);
        var stock = Map.of("tool", 1L);
        var bill = new LinkedHashMap<>(inputs);
        bill.remove("tool");
        var cheaper = new LinkedHashMap<>(inputs);
        cheaper.put("R5", 1L);
        var cheap = recipe("cheap", cheaper, outputs);
        var bindings = new LinkedHashMap<String, GraphRecipe<String>>();
        bindings.put(cheap.id(), cheap);
        bindings.put(old.id(), old);
        var plan = new GraphPlan<>("G", 1, true, new PlanStep.Batch("old", 1), bindings, inputs,
                stock, bill, PlanningStatus.refill(false), 0, 0);
        var offered = scope.equals("rebound") ? recipe("cheap", cheaper, outputs) : cheap;
        var excluded = scope.equals("excluded") ? Set.of("cheap") : Set.<String>of();
        var compiler = new GraphCompiler<>(List.of(offered, old));
        var b = budget(100_000, 8L << 20);
        try (var search = reopen(compiler, plan, stock, excluded, b)) {
            while (!search.step()) {}
            var paid = search.result();
            var expected = new LinkedHashMap<>(bill);
            if (!scope.equals("excluded")) expected.put("R5", 1L);
            for (var option : java.util.stream.Stream.concat(java.util.stream.Stream.of(paid),
                    paid.alternatives().stream()).toList()) {
                if (option.patternTimesExact().containsKey("cheap") && (scope.equals("excluded") ||
                        option.recipes().get("cheap") != offered)) throw new AssertionError("Stale or excluded binding");
            }
            check(expected.equals(paid.missing()), scope + " bill or source identity " + paid.missing());
            RefillWordPruningTest.literalVerify(paid, stock, Set.of());
        }
        check(b.reservedBytes() == 0, "retained invoice");
    }

    private static void reorder() {
        var consume = recipe("consume", Map.of("B", 1L), Map.of("G", 1L));
        var replenish = recipe("replenish", Map.of("ore", 1L), Map.of("B", 1L, "G", 1L));
        var rules = List.of(consume, replenish);
        var stock = Map.of("ore", 1L);
        var order = new PlanStep.Sequence(List.of(new PlanStep.Batch("consume", 1), new PlanStep.Batch("replenish", 1)));
        var original = new GraphPlan<>("G", 2, false, order, Map.of("consume", consume, "replenish", replenish),
                Map.of("ore", 1L, "B", 1L), Map.of(), Map.of("B", 1L), PlanningStatus.refill(false), 0, 0);
        var b = budget(100_000, 8L << 20);
        try (var search = reopen(new GraphCompiler<>(rules), original, stock, Set.of(), b)) {
            while (!search.step()) {}
            var paid = search.result();
            check(paid.status().executable() && paid.missing().isEmpty(), "lost a fully paid rearrangement");
            check(paid.patternTimesExact().equals(original.patternTimesExact()), "changed the paid recipes");
            MissingMaterialExpansionTest.verify(paid, stock);
        }
        check(b.reservedBytes() == 0, "retained order");
    }

    private static void finiteGoals() {
        for (long feed : new long[]{8, 9}) for (boolean reversed : List.of(false, true)) {
            var goals = new LinkedHashMap<String, BigInteger>();
            goals.put(reversed ? "G" : "A", BigInteger.ONE); goals.put(reversed ? "A" : "G", BigInteger.ONE);
            var b = budget(100_000, 8L << 20);
            var search = new DemandExpansion<>(BINDINGS, Map.of("feed", BigInteger.valueOf(feed), "B", BigInteger.ONE), goals, b).protectFinalGoals();
            try {
                while (!search.step()) {}
                check((search.result() != null) == (feed == 9), "Invented or lost a finite executable word");
                if (search.result() != null) {
                    var p = RefillWordPruningTest.literalPlan(RECIPES, search.result(), Map.of("A", 1L), STOCK, Set.of());
                    check(p.missing().equals(Map.of("B", 1L)), "Goal ordering added purchases");
                    RefillWordPruningTest.literalVerify(p, STOCK, Set.of());
                }
            } finally { search.close(); }
            check(b.reservedBytes() == 0, "Demand search leaked");
        }
    }
    private static GraphRecipe<String> recipe(String id, Map<String, Long> in, Map<String, Long> out) {
        return MissingMaterialExpansionTest.recipe(id, in, out);
    }
    private static PlanningBudget budget(long cap, long bytes) { return new PlanningBudget(0, cap, bytes, () -> false, System::nanoTime); }
    private static void check(boolean ok, String why) { if (!ok) throw new AssertionError(why); }
}
