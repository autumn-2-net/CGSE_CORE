// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** A throughput reservation must not become a prerequisite of a prepended supplier. */
public final class RefillWorkingStockTest {
    private static void run(int amount, int tools, int retain, boolean paid, int slots) {
        var source = new GraphRecipe<>("source", "source", List.of(new GraphRecipe.Slot<>("tool", 1)), Map.of("X", 1L));
        var use = new GraphRecipe<>("use", "use", List.of(new GraphRecipe.Slot<>("tool", 1),
                new GraphRecipe.Slot<>("X", 1)), Map.of("tool", 1L, "T", 1L));
        var compiler = new GraphCompiler<>(List.of(source, use));
        var budget = new PlanningBudget(0, 120_000, 32L << 20, () -> false, System::nanoTime);
        var graph = compiler.compile("T", Map.of(), Set.of(), budget);
        var stock = paid ? Map.of("X", (long) amount, "tool", (long) tools) : Map.of("tool", (long) tools);
        var seeds = retain == 0 ? Map.<String, Long>of() : Map.of("tool", (long) retain);
        var suffix = new PlanStep.Batch("use", amount);
        try (var assembly = new PlanAssembly<>("T", amount, false, suffix, Map.of("use", use),
                seeds, stock, Set.of(), graph, budget, System.nanoTime(), new CatalystPolicy(slots, 0))) {
            while (!assembly.step()) { }
            var tail = assembly.result();
            int floor = Math.max(1, retain);
            if (paid) {
                int parallel = Math.min(slots, Math.min(amount, tools));
                if (tail.initial().get("tool") != (long) Math.max(floor, parallel))
                    throw new AssertionError("Lost working copies " + tail.initial());
                PlanVerifier.verifyRuntimeInventory(tail);
            } else {
                if (tail.initial().get("tool") != floor || !tail.missing().equals(Map.of("X", (long) amount)))
                    throw new AssertionError("Optional copies leaked into an unpaid word " + tail.initial());
                try (var fill = new CountPayments<>(compiler, tail, stock, Set.of(), Set.of(),
                        true, false, budget).requestedSeeds(seeds)) {
                    while (!fill.step()) { }
                    var plan = fill.result();
                    int shortage = amount + floor - tools;
                    var bill = shortage > 0 ? Map.of("tool", BigInteger.valueOf(shortage)) : Map.of();
                    if (!bill.equals(plan.missingExact()) || plan.status().executable() != bill.isEmpty() ||
                            !plan.initialExact().equals(Map.of("tool", BigInteger.valueOf(amount + floor))) ||
                            !plan.initialExact().equals(PlanVerifier.initialExact(plan.steps(), plan.recipes(),
                                    "T", amount, plan.seeds())))
                        throw new AssertionError("Wrong prepended bill " + plan.initial() + " " + plan.missing());
                    if (plan.status().executable()) PlanVerifier.verifyRuntimeInventory(plan);
                }
            }
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("Assembly leaked reservations");
    }

    public static void main(String[] args) {
        for (int n : new int[]{4, 63, 4097}) for (int slots : new int[]{1, 3, 4096})
            for (int keep : new int[]{0, 2}) for (int tools : new int[]{n, n + 1, n + 2}) {
                run(n, tools, keep, true, slots);
                run(n, tools, keep, false, slots);
            }
        System.out.println("Refill working stock, prefix costs and retained seeds passed 108 cases");
    }
}
