// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.util.*;

/** Program admission follows actual regions, ports and lifted amounts. */
public final class DemandFootprintTest {
    private static PlanningBudget budget() {
        return new PlanningBudget(0, 1, 1, 8192, 1, () -> false, System::nanoTime);
    }

    private static void build(List<GraphRecipe<Integer>> rows, boolean fits) {
        var compiler = new GraphCompiler<>(rows);
        var selected = new LinkedHashMap<Integer, GraphRecipe<Integer>>();
        var recipes = new LinkedHashMap<String, GraphRecipe<Integer>>();
        var regions = new ArrayList<GraphCompiler.Region<Integer>>();
        for (var row : rows) {
            recipes.put(row.id(), row);
            selected.put(row.outputs().keySet().iterator().next(), row);
            regions.add(new GraphCompiler.Region<>(List.of(row), false));
        }
        Collections.reverse(regions);
        var graph = new GraphCompiler.Compiled<>(recipes, selected, List.copyOf(regions));
        check(compiler.demandProgram(graph, budget()) == null);
        GraphDemandProgram<Integer> program;
        long visits = 0;
        for (;;) {
            var b = budget();
            b.charge(1);
            b.compilationCharge(1);
            program = compiler.demandProgram(graph, b);
            check(b.compilationWork() == 1 && b.searchWork() == 1 && b.peakBytes() == 0);
            check(compiler.cacheMetrics().caches().get("demand_program").estimatedBytes() <= (8L << 20));
            if (program != null || b.cachePreparationWork() == 0) break;
            check(++visits <= rows.size() + 1L);
        }
        check((program != null) == fits);
        var hot = budget();
        check(compiler.demandProgram(graph, hot) == program && hot.nodes() == 0 && hot.cachePreparationWork() == 0);
        if (fits) {
            check(program.bytes <= GraphDemandProgram.MAX_BYTES);
            var first = program.region(0);
            check(first.inputs() == regions.get(0).recipes().get(0).inputs().size());
        }
    }

    private static void check(boolean value) {
        if (!value) throw new AssertionError();
    }

    public static void main(String[] args) {
        var chain = new ArrayList<GraphRecipe<Integer>>();
        for (int i = 0; i < 10_000; i++)
            chain.add(new GraphRecipe<>("r" + i, "r" + i, List.of(new GraphRecipe.Slot<>(i, 1)), Map.of(i + 1, 1L)));
        build(chain, true);
        for (int amount : List.of(1, 2)) {
            var slots = new ArrayList<GraphRecipe.Slot<Integer>>();
            for (int i = 0; i < 23_000; i++) slots.add(new GraphRecipe.Slot<>(i, amount));
            build(List.of(new GraphRecipe<>("wide", "wide", slots, Map.of(-1, 1L))), amount == 1);
        }
    }
}
