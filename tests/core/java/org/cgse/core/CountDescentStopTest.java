// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;

/** The first post-replay charge must not erase a better physical word. */
public final class CountDescentStopTest {
    private static final long WORK = 60_000_000;

    private static void checkWord(GraphPlan<String> plan, long stock, long needed) {
        var gap = needed > stock ? Map.of("ore", BigInteger.valueOf(needed - stock)) : Map.of();
        if (plan == null || plan.status().executable() != gap.isEmpty() || !plan.missingExact().equals(gap) ||
                !plan.initial().equals(Map.of("ore", needed)) || plan.amount() != 41)
            throw new AssertionError("wrong ore debit " + plan);
        PlanVerifier.verifyRuntimeInventory(plan.status().executable() ? plan : plan.fundedForVerification());
    }

    // This expensive but feasible input word uses 40 splits and one
    // recovery. A split contributes at most two delivered units, so 41
    // require at least 21 splits. With 20 recoveries this costs exactly 503.
    private static void improve(Map<String, GraphRecipe<String>> recipes, long stock) {
        var compiler = new GraphCompiler<>(List.copyOf(recipes.values()));
        var inventory = Map.of("ore", stock);
        var b = new PlanningBudget(0, WORK, 128L << 20, () -> false, System::nanoTime);
        var word = new PlanStep.Sequence(List.of(new PlanStep.Batch("split", 40),
                new PlanStep.Batch("binder", 1), new PlanStep.Batch("recover", 1)));
        var original = new GraphPlan<>("product", 41, false, word, recipes, Map.of("ore", 921L),
                Map.of(), Map.of("ore", 921L - stock), PlanningStatus.refill(false), 0, 0);
        checkWord(original, stock, 921);
        try (var descent = new BalanceTrial<>(compiler, "product", 41, inventory, Set.of(),
                false, true, b, 1L)) {
            descent.trimWitness(original);
            while (!descent.step()) {}
            var next = descent.result();
            checkWord(next, stock, 503);
            var replay = new RefillWitnessCheck<>(compiler, inventory, Set.of(), Map.of(), Set.of(), true, b);
            try {
                replay.compareOpening(original);
                replay.fromAssembly(descent.assembly());
                while (!replay.step(next, true)) {}
                if (!replay.accepted() || !replay.reducesBill(original))
                    throw new AssertionError("strict improvement failed physical repricing");
            } finally { replay.reset(); }
        }
        if (b.reservedBytes() != 0) throw new AssertionError("descent storage");
    }

    private static void solve(List<GraphRecipe<String>> recipes, long stock, boolean interrupt) {
        var compiler = new GraphCompiler<>(recipes);
        var owner = new AtomicReference<CountSupplySearch<String>>();
        // The next clock observation after the first optimal price fails.
        // A settled owner may have no such observation left.
        var b = new PlanningBudget(interrupt ? 1 : 0, WORK, WORK, WORK, 128L << 20, () -> false, () -> {
            var plan = owner.get() == null ? null : owner.get().result();
            return plan != null && plan.initial().getOrDefault("ore", 0L) == 503L ? 2_000_001L : 1L;
        });
        try (var search = new CountSupplySearch<>(compiler, "product", 41,
                Map.of("ore", stock), Set.of(), false, b, 1L)) {
            owner.set(search);
            try {
                while (!search.step()) {
                    if (search.blocked() && stock >= 503) throw new AssertionError("funded stock excluded");
                    var plan = search.result();
                    if (plan != null) {
                        long cost = plan.initial().getOrDefault("ore", 0L);
                        if (cost < 503) throw new AssertionError("unpaid split");
                        checkWord(plan, stock, cost);
                    }
                }
            } catch (PlanningBudget.Exhausted stop) {
                if (!interrupt || stop.limit() != PlanningStatus.Stop.TIMEOUT) throw stop;
            }
            checkWord(search.result(), stock, 503);
            if (!interrupt && search.blocked() != (stock < 503)) throw new AssertionError("wrong stock proof");
            System.out.println("stock=" + stock + " interrupt=" + interrupt + " work=" + b.searchWork());
        }
        if (b.reservedBytes() != 0) throw new AssertionError("supply storage");
    }

    public static void main(String[] args) {
        var recipes = new LinkedHashMap<String, GraphRecipe<String>>();
        recipes.put("split", new GraphRecipe<>("split", "split", List.of(new GraphRecipe.Slot<>("ore", 23)),
                Map.of("product", 1L, "return", 1L)));
        recipes.put("binder", new GraphRecipe<>("binder", "binder", List.of(new GraphRecipe.Slot<>("ore", 1)), Map.of("paste", 1L)));
        recipes.put("recover", new GraphRecipe<>("recover", "recover",
                List.of(new GraphRecipe.Slot<>("return", 1), new GraphRecipe.Slot<>("paste", 1)), Map.of("product", 1L)));
        for (long stock : new long[]{502L, 503L}) {
            improve(recipes, stock);
            var order = new ArrayList<>(recipes.values());
            for (int i = 0; i < order.size(); i++) {
                solve(order, stock, false);
                solve(order, stock, true);
                Collections.rotate(order, 1);
            }
        }
    }
}
