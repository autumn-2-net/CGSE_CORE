// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** A configuration can constrain startup without being a net material debit. */
public final class CountSupplyReadTest {
    private static final long AMOUNT = 1_000_000_937L;

    public static void main(String[] args) {
        for (boolean reverse : List.of(true, false)) {
            for (int inventory = 0; inventory <= 3; inventory++) verify(reverse, inventory);
        }
    }

    private static void verify(boolean reverse, int inventory) {
        var stock = new LinkedHashMap<>(Map.of("ore", AMOUNT, "other", 3L, "spare", 1L));
        if (inventory > 0) stock.put("key", (long) inventory);
        var first = make("required", "key");
        var finish = new GraphRecipe<>("finish", "finish", List.of(
                new GraphRecipe.Slot<>("part", 1),
                new GraphRecipe.Slot<>("key", 1, 1, true, true)), Map.of("G", 1L, "key", 1L));
        // Three copies are read at once by the first action. The
        // finishing action can use one of the same copies again.
        test(List.of(first, finish), stock, reverse, 3 - inventory);
        var plain = new GraphRecipe<>("plain", "plain", List.of(new GraphRecipe.Slot<>("part", 1)),
                Map.of("G", 1L));
        // Both alternatives have identical material columns and use
        // different returned configurations. The combined count is
        // mandatory but neither individual activation is mandatory.
        test(List.of(first, make("alternative", "other"), plain), stock, reverse, 0);
        // A positive producer may pay the read before the action fires.
        var own = new GraphRecipe<>("obtain", "obtain", List.of(new GraphRecipe.Slot<>("spare", 1)),
                Map.of("key", 3L));
        test(List.of(first, own, finish), stock, reverse, 0);
    }

    private static GraphRecipe<String> make(String id, String key) {
        return new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>("ore", 1),
                new GraphRecipe.Slot<>(key, 1, 1, true, true),
                new GraphRecipe.Slot<>(key, 2, 2, true, true)), Map.of("part", 1L, key, 3L));
    }

    private static void test(List<GraphRecipe<String>> actions, Map<String, Long> stock,
                             boolean reverse, int minimum) {
        var copy = new ArrayList<>(actions);
        if (reverse) Collections.reverse(copy);
        var compiler = new GraphCompiler<>(copy);
        var budget = new PlanningBudget(0, 1_000_000, 1_000_000, 8192, 32L << 20,
                () -> false, System::nanoTime);
        try (var search = new CountSupplySearch<>(compiler, "G", AMOUNT, stock,
                Set.of(), false, budget, System.nanoTime())) {
            while (!search.step()) {}
            if (search.blocked() != (minimum > 0)) throw new AssertionError("Incorrect read proof " + budget.diagnostics());
            var result = search.result();
            if (minimum > 0 && (!search.tight() || result == null ||
                    !result.missingExact().equals(Map.of("key", BigInteger.valueOf(minimum)))))
                throw new AssertionError("Expected exactly " + minimum + " key, got " +
                        (result == null ? "no invoice" : result.missingExact()) + " " + budget.diagnostics());
            if (result != null) {
                PlanVerifier.verify(result.status().executable() ? result : result.fundedForVerification());
                budget.release(search.takeCharge());
            }
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("Leaked read proof");
    }
}
