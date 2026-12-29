// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** Acyclic in remaining fuel, possibly cyclic in the two other materials.
 * Exhaust the physical markings, independently of count pricing, closure and macros. */
public final class OpeningOracleTest {
    private record State(int a, int b, int feed) {}

    private static boolean reachable(List<GraphRecipe<String>> recipes, int need, int opening, int feed) {
        var queue = new ArrayDeque<State>();
        var seen = new HashSet<State>();
        queue.add(new State(0, opening, feed));
        while (!queue.isEmpty()) {
            var s = queue.removeFirst();
            if (!seen.add(s)) continue;
            if (s.b >= need) return true;
            for (var recipe : recipes) {
                var take = recipe.inputs(); var give = recipe.outputs();
                int a = s.a - take.getOrDefault("a", 0L).intValue();
                int b = s.b - take.getOrDefault("b", 0L).intValue();
                int f = s.feed - take.getOrDefault("f", 0L).intValue();
                if (a < 0 || b < 0 || f < 0) continue;
                queue.add(new State(a + give.getOrDefault("a", 0L).intValue(),
                        b + give.getOrDefault("b", 0L).intValue(), f));
            }
        }
        return false;
    }

    public static void main(String[] args) {
        var random = new Random(163799);
        int calls = 0, improvements = 0;
        for (int i = 0; i < 192; i++) {
            var recipes = new ArrayList<GraphRecipe<String>>();
            var index = new LinkedHashMap<String, GraphRecipe<String>>();
            for (int j = 0; j < 2 + i % 3; j++) {
                boolean out = j % 2 == 0;
                var recipe = MissingMaterialExpansionTest.recipe("r" + j,
                        Map.of(out ? "b" : "a", 1L + random.nextInt(2), "f", 1L),
                        Map.of(out ? "a" : "b", 1L + random.nextInt(4)));
                recipes.add(recipe);
                index.put(recipe.id(), recipe);
            }
            int need = 2 + random.nextInt(6), held = random.nextInt(need), feed = random.nextInt(7);
            int want = held;
            while (!reachable(recipes, need, want, feed)) want++;
            for (int trial = 0; trial < 4; trial++) {
                if ((trial & 1) == 1) Collections.reverse(recipes);
                var budget = MissingMaterialExpansionTest.budget(1_000_000);
                int opening = need;
                try (var cycles = new CountTransferCycles<>(index, Set.of("a", "b"), "b", budget)) {
                    if (trial >= 2) while (!cycles.step()) {}
                    var stock = Map.of("b", BigInteger.valueOf(need - 1), "f", BigInteger.valueOf(feed));
                    try (var search = new BackwardCoverability<>(recipes, stock, Map.of("b", BigInteger.valueOf(need)),
                            Set.of(), cycles.actions(), budget, true)) {
                        search.priceOpening("b", BigInteger.valueOf(held));
                        do {
                            calls++;
                            while (!search.step()) {}
                            if (search.result() == BackwardCoverability.Result.CLOSED)
                                throw new AssertionError("Paid subproblem claimed closure");
                            if (search.result() != BackwardCoverability.Result.WITNESS) break;
                            var summary = SequenceSummary.of(search.witness(), index);
                            int next = Math.max(held, Math.max(summary.required("b").intValueExact(), need - summary.delta("b").intValueExact()));
                            if (next >= opening || summary.required("a").signum() != 0 ||
                                    summary.required("f").intValueExact() > feed || !reachable(recipes, need, next, feed))
                                throw new AssertionError("Invalid prefix");
                            opening = next;
                            improvements++;
                        } while (search.improveOpening(BigInteger.valueOf(opening - held)));
                    }
                }
                if (opening != want) throw new AssertionError("Example " + i + "/" + trial + " got " + opening + " expected " + want);
                if (budget.reservedBytes() != 0) throw new AssertionError("Workspace retained");
            }
        }
        System.out.println("Opening oracle: 768 projections; calls=" + calls + ", improvements=" + improvements);
    }
}
