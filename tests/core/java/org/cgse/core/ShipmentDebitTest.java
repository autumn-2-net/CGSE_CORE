// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;

/** Only deductions forced by the whole stock domain may settle a componentwise comparison. */
public final class ShipmentDebitTest {
    private static Map<String, Long> parts(String keys, long... units) {
        if (keys.length() != units.length) throw new AssertionError();
        Map<String, Long> amounts = new LinkedHashMap<>();
        for (int i = 0; i < units.length; i++) amounts.put(keys.substring(i, i + 1), units[i]);
        return amounts;
    }

    private static GraphRecipe<String> make(String id, Map<String, Long> inputs, Map<String, Long> outputs) {
        return new GraphRecipe<>(id, id,
                inputs.entrySet().stream().map(e -> new GraphRecipe.Slot<>(e.getKey(), e.getValue())).toList(),
                outputs);
    }

    @SafeVarargs
    private static void check(Map<String, Long> stock, Map<String, Long> sink, String alternative,
                              GraphRecipe<String>... sources) {
        Map<String, GraphRecipe<String>> recipes = new LinkedHashMap<>();
        for (var source : sources) recipes.put(source.id(), source);
        recipes.put("finish", make("finish", sink, parts("T", 1)));
        var compiler = new GraphCompiler<>(List.copyOf(recipes.values()));
        var budget = new PlanningBudget(0, 130000, 130000, 8192, 8L << 20,
                () -> false, System::nanoTime);
        boolean forced;
        GraphPlan<String> plan;
        try (var series = new SeriesBatchAllocation<>(compiler, "T", 1, stock, Map.of(), Set.of(),
                true, false, budget, System.nanoTime())) {
            while (!series.step()) {}
            forced = series.mandatoryDebits();
            plan = series.result();
            if (plan == null || !plan.status().executable()) throw new AssertionError(stock);
            PlanVerifier.verify(plan);
        }
        if (alternative == null) {
            if (!forced) throw new AssertionError("Unavoidable debit went unnoticed");
        } else {
            List<PlanStep> word = new ArrayList<>();
            for (var id : alternative.split(" ")) word.add(new PlanStep.Batch(id, 1));
            word.add(new PlanStep.Batch("finish", 1));
            try (var audit = new AllocationSearch.Candidate<>(new PlanStep.Sequence(word), recipes,
                    "T", 1, stock, Map.of(), Set.of(), false, true, false, budget, System.nanoTime())
                    .startupCatalog(compiler.verificationCatalog(), Set.of())) {
                while (!audit.step()) {}
                var other = audit.plan;
                if (other == null || !other.status().executable()) throw new AssertionError(alternative);
                PlanVerifier.verify(other);
                var comparison = new RefillFrontier.Comparison<>(other, plan, budget);
                while (!comparison.step()) {}
                if (forced && comparison.leftDominates() && !comparison.rightDominates())
                    throw new AssertionError("Excluded a cheaper physical allocation " + alternative);
            }
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("Debit comparison leaked memory");
    }

    public static void main(String[] args) {
        var pair = parts("AB", 1, 1);
        var bundle = make("full", parts("R", 2), pair);
        check(parts("R", 2), pair, null, bundle, make("alt", parts("S", 1), parts("A", 1)));
        check(parts("RS", 2, 2), parts("ABC", 1, 1, 1), "alt", bundle,
                make("alt", parts("RS", 1, 1), parts("ABC", 1, 1, 1)),
                make("c", parts("S", 2), parts("C", 1)));
        check(parts("R", 2), pair, "x alt", bundle,
                make("alt", parts("X", 1), pair), make("x", parts("R", 1), parts("X", 1)));
        for (boolean reusable : new boolean[]{false, true}) {
            var token = new GraphRecipe.Slot<>("R", 1, 0, true, reusable);
            check(parts("R", 2), pair, "alt", bundle,
                    new GraphRecipe<>("alt", "alt", List.of(token), reusable ? parts("ABR", 1, 1, 1) : pair));
        }
        // Manufacturing a stocked component out of another product can save its opening debit.
        check(parts("RX", 1, 1), parts("ABX", 1, 1, 1), "abc x",
                make("abc", parts("R", 1), parts("ABC", 1, 1, 1)),
                make("x", parts("C", 1), parts("X", 1)), make("a", parts("S", 1), parts("A", 1)));
        // A greedy pair of large lots can leave the raw feed worse off.
        check(parts("RS", 6, 1), parts("ABC", 3, 1, 1), "small large bc",
                make("small", parts("R", 2), parts("A", 1)), make("large", parts("R", 3), parts("A", 2)),
                make("bc", parts("S", 1), parts("BC", 1, 1)));
    }
}
