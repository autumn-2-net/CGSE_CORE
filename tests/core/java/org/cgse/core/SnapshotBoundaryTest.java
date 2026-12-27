// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletionException;

public final class SnapshotBoundaryTest {
    static GraphRecipe<String> recipe(String input, String output) {
        return new GraphRecipe<>("r", "pattern-" + input,
                List.of(new GraphRecipe.Slot<>(input, 1)), Map.of(output, 1L));
    }
    private static PlanningBudget budget() {
        return new PlanningBudget(0, 100_000, () -> false);
    }
    private static void prepared(boolean warm) {
        var holder = new PreparedCatalog<>(List.of(recipe("A","X")), Map.of());
        try (var scheduler = new PlanningScheduler(1, 1, 64, 10_000_000L)) {
            if (warm) {
                var b = budget();
                scheduler.submit(holder.build(b), b).join();
            }
            var b = budget();
            b.cancel();
            try {
                scheduler.submit(holder.build(b), b).join();
                throw new AssertionError("cancelled prepared build returned; warm=" + warm);
            } catch (CancellationException expected) {
                System.out.println("cancelled warm=" + warm + " compilation=" + b.compilationWork());
            } catch (CompletionException wrapper) {
                if (!(wrapper.getCause() instanceof CancellationException)) throw wrapper;
            }
        }
    }
    private static void summary() {
        Map<String,GraphRecipe<String>> bindings = new HashMap<>();
        bindings.put("r", recipe("A","X"));
        try (var summary = new SummaryComputation<>(new PlanStep.Batch("r",1), bindings, budget())) {
            boolean complete = summary.step();
            bindings.put("r", recipe("B","Y"));
            while (!complete) complete = summary.step();
            System.out.println(summary.result());
            if (!summary.result().delta().equals(Map.of("A",BigInteger.ONE.negate(),"X",BigInteger.ONE)))
                throw new AssertionError("a single batch mixed recipe versions");
        }
    }
    private static void full() {
        var compiler = new GraphCompiler<>(List.of(recipe("A","X")));
        var b = budget();
        b.cancel();
        try (var work = compiler.beginDomain("X", Set.of(), GraphMode.FULL, b)) {
            while (!work.step()) {}
            throw new AssertionError("cancelled FULL domain returned a compiler");
        } catch (CancellationException expected) {
            System.out.println("cancelled FULL");
        }
    }
    public static void main(String[] args) {
        if (args.length == 0) args = new String[]{"summary","cold","warm","full"};
        for (String test : args) switch (test) {
            case "summary" -> summary();
            case "cold" -> prepared(false);
            case "warm" -> prepared(true);
            case "full" -> full();
            default -> throw new IllegalArgumentException(test);
        }
    }
}
