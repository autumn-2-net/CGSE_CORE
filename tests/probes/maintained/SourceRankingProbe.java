// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
// Maintained from SourceRankingProbe-1e326465cf03. The original is archived in probes/java.
package org.cgse.core;

import java.util.*;

public final class SourceRankingProbe {
    private static GraphRecipe<String> r(String id, Map<String, Long> in, Map<String, Long> out) {
        var slots = new ArrayList<GraphRecipe.Slot<String>>();
        int n = 0;
        for (var e : in.entrySet()) slots.add(new GraphRecipe.Slot<>(e.getKey(), e.getValue(), n++, false, false));
        return new GraphRecipe<>(id, id, slots, out);
    }

    private static PlanningBudget budget(long work) {
        return new PlanningBudget(0, work, 128L << 20, () -> false, System::nanoTime);
    }

    private static List<GraphRecipe<String>> order(GraphCompiler<String> compiler, GraphSourceRanking<String> ranking,
            Map<String, Long> stock, String target, boolean byCost, PlanningBudget b) {
        var producers = compiler.producers(target);
        var tried = new HashSet<String>();
        var choices = new ArrayList<GraphRecipe<String>>();
        for (int n = 0; n < producers.size(); n++) {
            try (var choice = new GraphSourceAssignment<>(compiler, target, 1, stock, Set.of(), Map.of(),
                    key -> !key.equals(target), Set.of(), Map.of(target, tried), Map.of(), true, byCost, false, b)) {
                while (!choice.step(ranking)) {}
                if (choice.result() == null) throw new AssertionError("Unexpected admission failure");
                int id = choice.result().getOrDefault(target, 0);
                var selected = producers.get(id);
                if (!tried.add(selected.id())) throw new AssertionError("Duplicate source " + selected.id());
                choices.add(selected);
            }
        }
        if (!new HashSet<>(choices).equals(new HashSet<>(producers))) throw new AssertionError("Source lost");
        return choices;
    }

    private static void verify(GraphCompiler<String> compiler, Map<String, Long> stock,
                               Set<String> external, String target, String best) {
        var b = budget(10_000_000);
        var canonical = List.copyOf(compiler.producers(target));
        var reachable = new HashSet<>(external);
        stock.forEach((k, v) -> { if (v > 0) reachable.add(k); });
        boolean change = true;
        while (change) {
            change = false;
            for (var r : compiler.catalog())
                if (reachable.containsAll(r.inputs().keySet())) change |= reachable.addAll(r.executionOutputs().keySet());
        }
        try (var ranking = GraphSourceRanking.create(compiler, stock, external, target, true, b)) {
            while (!ranking.step()) {}
            for (boolean cost : List.of(false, true)) {
                var ordered = order(compiler, ranking, stock, target, cost, b);
                if (best != null && !best.equals(ordered.get(0).id())) throw new AssertionError("Lost " + best);
                boolean unknown = false, nonproductive = false;
                for (var rule : ordered) {
                    boolean productive = rule.executionOutputs().getOrDefault(target, 0L) >
                            rule.inputs().getOrDefault(target, 0L);
                    if (!productive && !nonproductive) {
                        nonproductive = true;
                        unknown = false;
                    }
                    if (productive && nonproductive) throw new AssertionError("Priority inversion");
                    boolean live = reachable.containsAll(rule.inputs().keySet());
                    if (live && unknown) throw new AssertionError("Reachable producer after a blocked source");
                    if (!live) unknown = true;
                }
            }
        }
        if (b.reservedBytes() != 0 || !compiler.producers(target).equals(canonical))
            throw new AssertionError("Producer order or workspace escaped");
    }

    public static void main(String[] args) {
        var c = new GraphCompiler<>(List.of(r("bad", Map.of("missing", 1L), Map.of("t", 1L)),
                r("a", Map.of("a", 1L), Map.of("t", 1L)), r("b", Map.of("b", 1L), Map.of("t", 1L))));
        for (String seed : List.of("a", "b", "a", "b"))
            verify(c, Map.of(seed, 1L), Set.of(), "t", seed);
        var cycle = new GraphCompiler<>(List.of(
                r("bad", Map.of("missing", 1L), Map.of("t", 1L)),
                r("up", Map.of("t", 1L), Map.of("a", 2L)),
                r("down", Map.of("a", 1L), Map.of("t", 2L))));
        verify(cycle, Map.of("t", 1L), Set.of(), "t", "down");
        var containers = new GraphCompiler<>(List.of(
                r("return", Map.of("container", 1L), Map.of("container", 1L, "product", 1L)),
                r("make", Map.of("metal", 1L), Map.of("container", 1L))));
        verify(containers, Map.of("container", 1L, "metal", 1L), Set.of(), "container", "make");
        Random random = new Random(834819);
        for (int trial = 0; trial < 1000; trial++) {
            var catalog = new ArrayList<GraphRecipe<String>>();
            for (int id = 0; id < 100; id++) {
                var in = new LinkedHashMap<String, Long>();
                var out = new LinkedHashMap<String, Long>();
                for (int k = 0; k < random.nextInt(4); k++) in.put("k" + random.nextInt(30), 1 + random.nextLong(4));
                for (int k = 0; k < 1 + random.nextInt(2); k++) out.put("k" + random.nextInt(30), 1 + random.nextLong(4));
                catalog.add(r("r" + id, in, out));
            }
            var compiler = new GraphCompiler<>(catalog);
            verify(compiler, Map.of("k1", 3L, "k5", 7L), Set.of("k2"), "k0", null);
            verify(compiler, Map.of("k3", 7L), Set.of(), "k0", null);
        }
        var many = new ArrayList<GraphRecipe<String>>();
        many.add(r("bad", Map.of("dead", 1L), Map.of("t", 1L)));
        many.add(r("good", Map.of("k1000", 1L), Map.of("t", 1L)));
        for (int i = 0; i < 1000; i++) many.add(r("path" + i, Map.of("k" + i, 1L), Map.of("k" + (i + 1), 1L)));
        for (int i = 0; i < 68000; i++) many.add(r("noise" + i, Map.of("no" + i, 1L), Map.of("out" + i, 1L)));
        var big = new GraphCompiler<>(many);
        var stock = Map.of("k0", 1L);
        verify(big, stock, Set.of(), "t", "good");
        var limited = budget(1024);
        try (var ranking = GraphSourceRanking.create(big, stock, Set.of(), "t", true, limited)) {
            while (!ranking.step()) {}
        } catch (PlanningBudget.Exhausted stop) {
            if (stop.limit() != PlanningBudget.Limit.SEARCH_LIMIT) throw stop;
        }
        if (limited.reservedBytes() != 0 || big.producers("t").size() != 2) throw new AssertionError("Cutoff leak");
        verify(big, stock, Set.of(), "t", "good");
    }
}
