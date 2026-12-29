// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** Another search can spend the request ledger while this continuation is parked. */
public final class HistoricalWorkAccountingTest {
    private record Receipt(Object value, long work, int visits) {}

    public static void main(String[] args) {
        if (!source(false).equals(source(true)) || !backward(false).equals(backward(true)))
            throw new AssertionError("Unrelated work changed a suspended search");
        for (int quantity = 0; quantity < 4; quantity++) {
            startup(quantity, false);
            startup(quantity, true);
        }
        System.out.println("Source choices and backward witnesses unchanged across paid work, 8 startup controls");
    }

    private static GraphRecipe<String> recipe(String id, Map<String, Long> in, Map<String, Long> out) {
        return new GraphRecipe<>(id, id, in.entrySet().stream()
                .map(e -> new GraphRecipe.Slot<>(e.getKey(), e.getValue())).toList(), out);
    }

    private static PlanningBudget budget() {
        return new PlanningBudget(0, 100_000_000, 128L << 20, () -> false, System::nanoTime);
    }

    private static Receipt source(boolean noise) {
        var b = budget();
        var recipes = List.of(recipe("bad", Map.of("A", 2L), Map.of("T", 1L)),
                recipe("good", Map.of("B", 1L), Map.of("T", 1L)));
        var compiler = new GraphCompiler<>(recipes);
        GraphCompiler.Compiled<String> graph;
        try (var compilation = compiler.begin("T", Set.of(), Map.of(), Set.of(), b)) {
            while (!compilation.step()) {}
            graph = compilation.result();
        }
        var model = RecipeCountModel.create(compiler, "T", 1, Map.of("A", 1L, "B", 1L),
                Map.of(), Set.of(), Set.of(), true, b);
        long start = b.nodes(), foreign = noise ? 1_000_000 : 0;
        int visits = 0;
        Map<String, Integer> result;
        try (var proofs = new OrderProofs<>(model, b);
             var search = new SourceExplanation<>(proofs, compiler, "T", Set.of(), Set.of(), graph, Map.of(), b)) {
            while (!search.step()) if (++visits == 1 && noise) b.charge(foreign);
            result = search.result();
        }
        if (visits == 0 || b.reservedBytes() != 0) throw new AssertionError("Missing source handoff or leaked workspace");
        return new Receipt(result, b.nodes() - start - foreign, visits);
    }

    private static Receipt backward(boolean noise) {
        var b = budget();
        var recipes = new ArrayList<GraphRecipe<String>>();
        for (int i = 0; i < 12; i++)
            recipes.add(recipe("r" + i, Map.of("p" + i, 1L), Map.of("p" + (i + 1), 1L)));
        long foreign = noise ? 1_000_000 : 0;
        int visits = 0;
        PlanStep result;
        try (var search = new BackwardCoverability<>(recipes, Map.of("p0", BigInteger.ONE),
                Map.of("p12", BigInteger.ONE), Set.of(), List.of(), b)) {
            while (!search.step()) if (++visits == 1 && noise) b.charge(foreign);
            if (search.result() != BackwardCoverability.Result.WITNESS) throw new AssertionError("Missing chain");
            result = search.witness();
            var goal = new LinkedHashMap<String, BigInteger>();
            for (int i = 0; i <= 12; i++) goal.put("p" + i, i == 12 ? BigInteger.ONE : BigInteger.ZERO);
            CountReachabilityTest.verifyWord(recipes, Map.of("p0", 1L), goal, result);
        }
        if (visits == 0 || b.reservedBytes() != 0) throw new AssertionError("Missing backward handoff or leaked workspace");
        return new Receipt(result, b.nodes() - foreign, visits);
    }

    private static void startup(int quantity, boolean warm) {
        var recipes = List.of(recipe("too_big", Map.of("A", 3L), Map.of("A", 4L)),
                recipe("small", Map.of("A", 2L), Map.of("B", 1L)),
                recipe("turnover", Map.of("A", 1L), Map.of("A", 1L)),
                recipe("finish", Map.of("B", 1L), Map.of("T", 1L)));
        var compiler = new GraphCompiler<>(recipes);
        var b = budget();
        if (warm) try (var builder = new GraphCatalogIndex.Builder<>(recipes, b)) {
            for (int i = 0; i < recipes.size(); i++) builder.add(recipes.get(i), i);
            while (!builder.step()) {}
            compiler.rememberCatalogIndex(builder.result());
        }
        try (var search = new MissingStockAnalysis<>(compiler, "T", Map.of("A", (long) quantity),
                Set.of(), Set.of(), Set.of(), true, b)) {
            while (!search.step()) {}
            if (search.blocked() != (quantity < 2) || search.unreachableRecipes().contains("too_big") != (quantity < 3))
                throw new AssertionError("Wrong startup threshold " + quantity + "/" + warm);
        }
        if (b.reservedBytes() != 0) throw new AssertionError("Startup leak");
    }
}
