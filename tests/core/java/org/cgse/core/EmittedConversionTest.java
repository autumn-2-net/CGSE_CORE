// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.util.*;

/** External supply can coexist with a recipe producing the same key.
 * No finite conversion can charge an emitter for a perpetual loss. */
public final class EmittedConversionTest {
    private static GraphRecipe<String> r(String name, Map<String,Long> input, Map<String,Long> output) {
        var slots = new ArrayList<GraphRecipe.Slot<String>>();
        new TreeMap<>(input).forEach((k, v) -> slots.add(new GraphRecipe.Slot<>(k, v, slots.size())));
        return new GraphRecipe<>(name, name, slots, output);
    }

    private static Map<String,Long> check(List<GraphRecipe<String>> all, GraphRecipe<String> spent,
                                           Map<String,Long> stock, Set<String> external, Set<String> excluded) {
        var budget = new PlanningBudget(0, 128_000, 1L << 20, () -> false, System::nanoTime);
        try (var guard = new SeedStartupGuard<>(all, excluded, SequenceSummary.recipe(spent),
                stock, Map.of(), external, "G", 1, budget)) {
            while (!guard.step()) {}
            return Map.copyOf(guard.lost());
        } finally {
            if (budget.reservedBytes() != 0) throw new AssertionError("startup lease");
        }
    }

    public static void main(String[] args) {
        for (long lot : new long[]{1, 2, 19}) for (boolean deep : List.of(false, true)) {
            var grow = r("grow", Map.of("B", lot, "C", 2L), Map.of("B", lot + 1, "W", 1L));
            var drain = r("drain", Map.of("B", lot), Map.of("G", 1L));
            var recipes = new ArrayList<>(List.of(drain, grow, r("makeC", Map.of(deep ? "D" : "B", 1L), Map.of("C", 1L))));
            if (deep) recipes.add(r("makeD", Map.of("B", 1L), Map.of("D", 1L)));
            var emitted = Set.of("C");
            for (long leftover : new TreeSet<>(List.of(0L, lot - 1, lot))) {
                var stock = Map.of("B", lot + leftover, "C", 6L);
                var need = check(recipes, drain, stock, emitted, Set.of());
                var expected = leftover < lot ? Map.of("B", lot) : Map.of();
                if (!need.equals(expected)) throw new AssertionError("restart " + lot + "/" + deep + "/" + leftover + " " + need);
                // Without an emitter the finite pool loses one token per
                // growth and never increases in the other conversions.
                if (!check(recipes, drain, stock, Set.of(), Set.of()).isEmpty())
                    throw new AssertionError("finite conversion");
            }
            // Doubling C per transfer changes the finite pool into an
            // inexhaustible W source. Even though 1 B can buy 2 C, the
            // first B receipt always requires a full lot.
            var productive = new ArrayList<>(recipes);
            productive.set(2, r("makeC", Map.of(deep ? "D" : "B", 1L), Map.of("C", 2L)));
            var almost = Map.of("B", 2 * lot - 1, "C", 6L);
            if (!check(productive, drain, almost, Set.of(), Set.of()).equals(Map.of("B", lot)))
                throw new AssertionError("productive conversion");
            // L exists only after delivery. It stays a valid alternate
            // representation unless its conversion is unavailable.
            var pay = r("pay", Map.of("B", lot), Map.of("G", 1L, "L", 1L));
            recipes.add(pay);
            recipes.add(r("repay", Map.of("L", 1L), Map.of("B", lot)));
            var oneLot = Map.of("B", lot);
            if (!check(recipes, pay, oneLot, emitted, Set.of()).isEmpty()) throw new AssertionError("redeemable");
            if (!check(recipes, pay, oneLot, emitted, Set.of("repay")).equals(oneLot))
                throw new AssertionError("excluded");
            if (!check(recipes, pay, oneLot, Set.of("B", "C"), Set.of("repay")).isEmpty())
                throw new AssertionError("root emitted");
        }
        var sell = r("sell", Map.of("B", 1L), Map.of("G", 1L));
        var mixed = List.of(sell, r("fee", Map.of("B", 1L), Map.of("F", 1L)),
                r("start", Map.of("B", 1L), Map.of("D", 1L)),
                r("end", Map.of("D", 1L), Map.of("C", 1L)),
                r("gain", Map.of("B", 2L, "F", 1L, "C", 2L), Map.of("B", 4L, "W", 1L)));
        // The direct F quote and indirect C path belong to a finite pool.
        // Emitting D breaks it. Then the first growth needs 2 B and an
        // additional B for F, unless F was already stocked.
        var stock = Map.of("B", 2L, "C", 6L);
        if (!check(mixed, sell, stock, Set.of(), Set.of()).isEmpty()) throw new AssertionError("mixed pool");
        if (!check(mixed, sell, stock, Set.of("D"), Set.of()).equals(Map.of("B", 3L)))
            throw new AssertionError("mixed opening");
        if (!check(mixed, sell, Map.of("B", 2L, "C", 6L, "F", 1L), Set.of("D"), Set.of()).equals(Map.of("B", 2L)))
            throw new AssertionError("mixed credit");
    }
}
