// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;

/** A real order with three pairwise startup options plus inert saleable coproducts. */
public final class SeedSupportOwnerTest {
    private static final int T = -1;
    private static final long MEMORY = 64L << 20;
    private static final int[][] PAIRS = {{0, 1}, {1, 2}, {0, 2}};

    private static GraphRecipe<Integer> rule(int id, int width, boolean preview) {
        int a = PAIRS[id][0], b = PAIRS[id][1];
        var returns = new LinkedHashMap<Integer, Long>();
        returns.put(T, 1L);
        returns.put(a, 1L);
        returns.put(b, 1L);
        if (id == 0) for (int i = 3; i < width; i++) returns.put(i, 1L);
        var slots = new ArrayList<>(List.of(new GraphRecipe.Slot<>(a, 1), new GraphRecipe.Slot<>(b, 1)));
        if (preview) slots.add(new GraphRecipe.Slot<>(-2, 1));
        return new GraphRecipe<>("r" + id, "r" + id, slots, returns);
    }

    private static void check(boolean condition, Object detail) {
        if (!condition) throw new AssertionError(detail);
    }

    // Every legal first firing uses two distinct catalysts from 0,1,2.
    // The recipe in the returned word suffices with just its own pair.
    private static void verify(GraphPlan<Integer> p, List<GraphRecipe<Integer>> recipes, boolean preview) {
        check(p.status().executable() != preview && p.target() == T && p.amount() == 1 && p.preserveSeeds(), "scope changed");
        check(p.missing().equals(preview ? Map.of(-2, 1L) : Map.of()), "changed purchase");
        for (var recipe : recipes) {
            long need = recipe.inputs().keySet().stream().filter(k -> k >= 0 && k <= 2).count();
            check(need == 2 && recipe.outputs().get(T) == 1L, "independent first-step floor");
        }
        check(p.steps() instanceof PlanStep.Batch, "unexpected witness");
        var step = (PlanStep.Batch) p.steps();
        var stock = new LinkedHashMap<>(p.seeds());
        if (preview) stock.put(-2, 1L);
        var r = p.recipes().get(step.recipe());
        check(recipes.contains(r) && p.seeds().size() == 2 && step.runs() == 1, "wrong recipe");
        for (var in : r.inputs().entrySet()) {
            long left = stock.getOrDefault(in.getKey(), 0L) - in.getValue();
            check(left >= 0, "borrowed unreported catalyst");
            stock.put(in.getKey(), left);
        }
        r.executionOutputs().forEach((key, amount) -> stock.merge(key, amount, Long::sum));
        check(stock.getOrDefault(T, 0L) == 1, "failed delivery");
        for (var e : p.seeds().entrySet()) check(stock.getOrDefault(e.getKey(), 0L) >= e.getValue(), "lost seed");
        PlanVerifier.verify(preview ? p.fundedForVerification() : p);
    }

    private static void run(int width, int rotation, boolean preview, long work) {
        var inventory = new LinkedHashMap<Integer,Long>();
        for (int i = 0; i < width; i++) inventory.put(i, 1L);
        var all = new ArrayList<GraphRecipe<Integer>>();
        for (int i = 0; i < 3; i++) all.add(rule(i, width, preview));
        var witness = all.get(0);
        Collections.rotate(all, rotation);
        var p = new GraphPlan<>(T, 1, true, new PlanStep.Batch(witness.id(), 1), Map.of(witness.id(), witness),
                witness.inputs(), Map.of(0, 1L, 1, 1L), preview ? Map.of(-2, 1L) : Map.of(),
                preview ? PlanningStatus.refill(false) : PlanningStatus.funded(), 0, 0);
        verify(p, all, preview);
        var b = new PlanningBudget(0, work, MEMORY, () -> false, System::nanoTime);
        boolean closed = false;
        int visits = 0;
        try (var search = new SeedOptimization<>(new GraphCompiler<>(all), p, inventory, Map.of(), Set.of(), Set.of(), true, b)) {
            boolean done;
            do {
                done = search.step();
                check(++visits <= 100_000, "no completion");
                check(search.lowerBound() <= 2, "unsound seed floor");
                var result = search.result();
                if (search.cardinalityProven() && !closed) {
                    closed = true;
                    var proof = result.seedOptimality();
                    check(proof.cardinalityProven() && proof.lowerTypeBound() == 2 && proof.types() == 2 &&
                            proof.fundedPreview() == preview && !proof.baseMaterialTradeoff(), "inapplicable proof");
                    if (!done) check(!proof.quantitiesParetoProven(), "premature Pareto conclusion");
                    verify(result, all, preview);
                }
            } while (!done);
            verify(search.result(), all, preview);
            var proof = search.result().seedOptimality();
            if (work >= 60_000) {
                check(proof.cardinalityProven() && proof.quantitiesParetoProven(), b.diagnostics());
            }
        } finally {
            check(b.reservedBytes() == 0, "memory leak " + b.reservedBytes());
        }
    }

    public static void main(String[] args) {
        for (int width : new int[]{3, 63, 64, 65, 128}) {
            for (int rotation = 0; rotation < 3; rotation++) {
                for (boolean preview : new boolean[]{false, true}) {
                    run(width, rotation, preview, 60_000_000L);
                    if (width == 128) run(width, rotation, preview, 60_000L);
                }
            }
        }
        for (int grant : new int[]{16_384, 32_768, 49_152, 65_536}) run(128, 0, false, grant);
    }
}
