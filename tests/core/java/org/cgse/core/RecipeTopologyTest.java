// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.util.*;

/** Folding is a bounded display transformation. The physical graph stays intact. */
public final class RecipeTopologyTest {
    private static GraphRecipe<String> recipe(String id, List<String> inputs, Map<String, Long> outputs) {
        return new GraphRecipe<>(id, id, inputs.stream().map(key -> new GraphRecipe.Slot<>(key, 1)).toList(), outputs);
    }

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    public static void main(String[] args) {
        var source = new PlanTopology<>(List.of(
                recipe("a", List.of("ore"), Map.of("x", 2L, "y", 1L)),
                recipe("b", List.of("ore"), Map.of("x", 3L)),
                recipe("c", List.of("x", "y"), Map.of("product", 1L)),
                recipe("d", List.of("seed"), Map.of("seed", 2L))), List.of("unused"));
        var folded = source.recipesOnly();
        check(source.edges().size() == 10 && source.nodes().size() == 10, "Changed original");
        check(folded.recipesOnly() == folded, "Repeated projection");
        check(folded.nodes().stream().map(PlanTopology.Node::recipe).toList().equals(List.of("a", "b", "c", "d")), "Identity");
        var links = new HashSet<String>();
        for (var edge : folded.edges()) {
            check(edge.perRun() == 0, "Invented a transfer quantity");
            links.add(folded.nodes().get(edge.from()).recipe() + folded.nodes().get(edge.to()).recipe());
        }
        check(links.equals(Set.of("ac", "bc", "dd")) && folded.edges().size() == links.size(), "Coproduct " + links);
        check(folded.groups().get(folded.groupOf(3)).cyclic(), "Single-recipe cycle");
        check(new PlanTopology<String>(List.of(), List.of("raw")).recipesOnly().nodes().isEmpty(), "Standalone material");
        var wide = new ArrayList<GraphRecipe<String>>();
        for (int i = 0; i < 512; i++) {
            wide.add(recipe("p" + i, List.of("raw" + i), Map.of("pool", 1L)));
            wide.add(recipe("c" + i, List.of("pool"), Map.of("out" + i, 1L)));
        }
        var view = new PlanTopology<>(wide).recipesOnly();
        check(view.nodes().size() == 1025 && view.edges().size() == 1024, "Expanded the producer/consumer cross product");
        int j = view.nodes().stream().filter(n -> "pool".equals(n.resource())).findFirst().orElseThrow().id();
        for (var edge : view.edges()) check(edge.from() == j || edge.to() == j, "Bypassed the junction");
        System.out.println("RecipeTopologyTest PASS");
    }
}
