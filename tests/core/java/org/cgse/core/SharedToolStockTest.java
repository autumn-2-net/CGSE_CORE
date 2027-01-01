// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** Working copies and the required return floor serve different purposes. */
public final class SharedToolStockTest {
    private static GraphRecipe<String> recipe(String id, String input, String output) {
        return new GraphRecipe<>(id, id,
                List.of(new GraphRecipe.Slot<>(input, 1), new GraphRecipe.Slot<>("tool", 1)),
                Map.of(output, 1L, "tool", 1L));
    }

    private static void check(boolean reverse, long n, int parallelism, long available) {
        var left = recipe("left", "in", "part");
        var right = recipe("right", "part", "out");
        var catalog = new GraphCompiler<>(reverse ? List.of(right, left) : List.of(left, right));
        var stock = Map.of("in", n, "tool", available);
        var budget = new PlanningBudget(0, 1_000_000, () -> false);
        var task = new GraphPlanner<>(catalog).begin("out", n, stock, true, true, budget)
                .catalysts(new CatalystPolicy(parallelism, 0));
        try {
            while (!task.step()) {}
            var plan = task.result();
            if (available == 0) {
                if (plan.status().executable() || !BigInteger.ONE.equals(plan.missingExact().get("tool")))
                    throw new AssertionError("Borrowed an unfunded tool or billed optional copies " + plan.missingExact());
                PlanVerifier.verify(plan.fundedForVerification());
            } else {
                long copies = Math.min(n, Math.min(available, parallelism));
                if (!plan.status().executable() || !plan.initial().equals(Map.of("in", n, "tool", copies))
                        || !plan.seeds().equals(Map.of("tool", 1L)))
                    throw new AssertionError(stock + " lanes=" + parallelism + " " + plan.initialExact() + " " + plan.seeds());
                PlanVerifier.verifyRuntimeInventory(plan);
            }
        } finally {
            task.close();
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("Leaked tool workspace");
    }

    public static void main(String[] args) {
        for (boolean reverse : List.of(false, true))
            for (long n : new long[]{3, 100, Long.MAX_VALUE})
                for (int width : new int[]{1, 7})
                    for (long tools : new long[]{0, 1, 4, 16}) check(reverse, n, width, tools);
    }
}
