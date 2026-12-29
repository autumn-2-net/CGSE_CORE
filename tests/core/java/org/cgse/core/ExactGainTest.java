// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** Same material goal of MAX + 1. The exact opening stock decides whether a second production row is built. */
public final class ExactGainTest {
    private static long checkRows(boolean wide, long retained, int required) {
        var seed = Map.of("T", retained);
        var stock = PlanningInventory.exactSnapshot(Map.of("R", BigInteger.ONE, "T",
                BigInteger.valueOf(Long.MAX_VALUE).add(wide ? BigInteger.ONE : BigInteger.ZERO)));
        var recipe = new GraphRecipe<>("make", "make", List.of(new GraphRecipe.Slot<>("R", 1L)), Map.of("T", 1L));
        long charged = check(new GraphCompiler<>(List.of(recipe)), stock, seed, required, 1L << 20);
        var compiler = new GraphCompiler<>(List.of(recipe));
        // Test both sides of the measured limit on the same catalog before
        // and after immutable rows are cached, including after a refusal.
        for (int pass = 0; pass < 3; pass++) {
            check(compiler, stock, seed, 0, charged - 1);
            if (check(compiler, stock, seed, required, charged) != charged)
                throw new AssertionError("reservation changed after warming");
        }
        return charged;
    }

    private static long check(GraphCompiler<String> compiler, Map<String, Long> stock,
                              Map<String, Long> seed, int required, long limit) {
        var b = new PlanningBudget(0, 1_000_000, limit, () -> false, System::nanoTime);
        try (var model = RecipeCountModel.forProofs(compiler, "T", 1, stock, seed, Set.of(), Set.of(), true, b)) {
            if (required == 0 ? model != null : model == null || model.constraints.size() - model.rowKeys.size() != required)
                throw new AssertionError("incorrect production rows, expected " + required + " at " + limit);
            return b.reservedBytes();
        } finally {
            if (b.reservedBytes() != 0) throw new AssertionError("leak");
        }
    }

    public static void main(String[] args) {
        long one = checkRows(false, Long.MAX_VALUE, 1);
        long wide = checkRows(true, Long.MAX_VALUE, 2);
        long retained = checkRows(false, Long.MAX_VALUE - 1, 2);
        if (one >= wide || wide != retained) throw new AssertionError("extra production row not charged consistently");
    }
}
