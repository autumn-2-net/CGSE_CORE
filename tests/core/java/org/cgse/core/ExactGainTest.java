// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** Same material goal of MAX + 1. The exact opening stock decides whether a second production row is built. */
public final class ExactGainTest {
    static final long BASE = (512L << 10) + 5L * 128;
    static final long ROW = 128 + 96;

    static void run(String arg) {
        var mode = arg.replace("old", "");
        boolean wide = !mode.equals("normal") && !mode.equals("check");
        long cap = BASE + (mode.equals("room") || mode.equals("check") ? 2 : 1) * ROW;
        var seed = Map.of("T", mode.equals("check") ? Long.MAX_VALUE - 1 : Long.MAX_VALUE);
        var stock = PlanningInventory.exactSnapshot(Map.of("R", BigInteger.ONE, "T",
                BigInteger.valueOf(Long.MAX_VALUE).add(wide ? BigInteger.ONE : BigInteger.ZERO)));
        var recipe = new GraphRecipe<>("make", "make", List.of(new GraphRecipe.Slot<>("R", 1L)), Map.of("T", 1L));
        var compiler = new GraphCompiler<>(List.of(recipe));
        int required = (wide || mode.equals("check")) ? 2 : 1;
        for (int pass = 0; pass < 3; pass++) {
            long limit = pass < 2 && mode.equals("warm") ? BASE + 2 * ROW : cap;
            var b = new PlanningBudget(0, 1_000_000, 1_000_000, 8192, limit,
                    () -> false, System::nanoTime, !arg.endsWith("old"));
            boolean fail;
            try (var model = RecipeCountModel.forProofs(compiler, "T", 1, stock, seed, Set.of(), Set.of(), true, b)) {
                int rows = model == null ? 0 : model.constraints.size() - model.rowKeys.size();
                fail = limit < BASE + required * ROW ? model != null :
                        model == null || rows != required || b.reservedBytes() < BASE + required * ROW;
            }
            if (b.reservedBytes() != 0) throw new AssertionError("leak");
            if (fail && (!mode.equals("warm") || pass == 2)) throw new AssertionError("incorrect row reservation");
        }
    }

    public static void main(String[] args) {
        if (args.length == 0) args = "normal check room cold warm roomold coldold warmold".split(" ");
        for (String arg : args) run(arg);
    }
}
