// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;

/** A learned contradiction from all sources is already certified when handed to
 * the integer arm. A source prefix, changed funding, or a changed catalog is not. */
public final class SourceRootReceiptTest {
    private static final long WIDE = 1_000_000L;
    private static GraphRecipe<String> press(String id, String input) {
        return new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>(input, 1)), Map.of("plate", 1L));
    }
    private static long run(String mode, long paid) {
        boolean conditional = mode.startsWith("restricted"), supplied = mode.startsWith("supplied");
        boolean changed = mode.startsWith("catalog");
        var a = press("A", "ore");
        var d = press("B", "dust");
        var compiler = new GraphCompiler<>(List.of(a,d));
        var destination = changed ? new GraphCompiler<>(List.of(a, press("B", "scrap"))) : compiler;
        Map<String, Long> stock = conditional ? Map.of("dust", 1L) : changed ? Map.of("scrap", 1L) : Map.of();
        Map<String, Long> finalStock = supplied ? Map.of("ore", 1L) : stock;
        var b = new PlanningBudget(0, WIDE, WIDE, 0, 16L << 20, () -> false, () -> 1L);
        var model = RecipeCountModel.forProofs(compiler, "plate", 1L, stock, Map.of(), Set.of(), Set.of(), false, b);
        try (var proofs = new OrderProofs<>(model, b)) {
            int index = compiler.producers("plate").indexOf(a);
            var choices = Map.of("plate", index);
            var graph = compiler.compile("plate", choices, Set.of(), b);
            if (!graph.recipes().keySet().equals(Set.of("A"))) throw new AssertionError("source fixture");
            try (var explanation = new SourceExplanation<>(proofs,compiler,"plate",Set.of(),Set.of(),graph,choices,b)) {
                while (!explanation.step()) {}
                if (explanation.result() == null) throw new AssertionError("no explanation " + b.diagnostics());
            }
            var published = proofs.forModel(model);
            if (published.isEmpty() || published.stream().anyMatch(f -> f.assumptions().isEmpty()) == conditional)
                throw new AssertionError("wrong proof scope " + published);
            if (paid < 0) {
                try (var copy = RecipeCountModel.create(destination,"plate",1L,finalStock,Map.of(),Set.of(),Set.of(),false,b)) {
                    long cost = b.searchWork();
                    var rows = proofs.forModel(copy);
                    if (rows.isEmpty() != (supplied || changed)) throw new AssertionError("wrong transfer " + rows);
                    return cost;
                }
            }
            if (mode.startsWith("work")) b.charge(WIDE - paid);
            try (var search = new IntegerCountSearch<>(destination,"plate",1L,finalStock,Map.of(),Set.of(),Set.of(),
                    false,false,b,0L,proofs)) {
                boolean upfront = search.infeasible();
                while (!search.step()) {}
                if (conditional || supplied || changed) {
                    if (upfront || search.infeasible() || search.result()==null || !search.result().status().executable())
                        throw new AssertionError("invalid negative transfer");
                    PlanVerifier.verify(search.result());
                } else if (!search.infeasible() || search.result()!=null) throw new AssertionError("closed all sources lost");
            }
            return paid;
        } finally {
            if (b.reservedBytes()!=0) throw new AssertionError("unreleased " + b.reservedBytes());
        }
    }

    private static void producerScope() {
        var missing = press("A", "ore");
        var funded = press("B", "dust");
        var full = new GraphCompiler<>(List.of(missing, funded));
        var subset = new GraphCompiler<>(full.catalog(), Map.of("plate", List.of(missing)),
                GraphMode.FULL, full.verificationCatalog());
        var reverse = new GraphCompiler<>(full.catalog(), Map.of("plate", List.of(funded, missing)),
                GraphMode.FULL, full.verificationCatalog());
        var b = new PlanningBudget(0, WIDE, WIDE, 0, 16L << 20, () -> false, () -> 1L);
        var stock = Map.of("dust", 1L);
        var choices = Map.of("plate", full.producers("plate").indexOf(funded));
        var graph = full.compile("plate", choices, Set.of(), b);
        PlanVerifier.verifyRuntimeInventory(new GraphPlan<>("plate", 1, false, new PlanStep.Batch("B", 1),
                graph.recipes(), stock, Map.of(), Map.of(), PlanningStatus.funded(), 0, 0));
        var reduced = RecipeCountModel.forProofs(subset, "plate", 1, stock, Map.of(), Set.of(), Set.of(), true, b);
        try (var proofs = new OrderProofs<>(reduced, b);
             var why = new SourceExplanation<>(proofs, full, "plate", Set.of(), Set.of(), graph, choices, b)) {
            if (subset.catalog() != full.catalog() || !proofs.sameSources(subset, "plate", Set.of(), Set.of()))
                throw new AssertionError("source fixture");
            while (!why.step()) {}
            if (why.result() != null || proofs.rootBlocked() || proofs.sourceConflict(choices) != null)
                throw new AssertionError("a restricted producer list rejected a verified execution");
        }
        var both = RecipeCountModel.forProofs(full, "plate", 1, stock, Map.of("dust", 1L), Set.of(), Set.of(), true, b);
        try (var proofs = new OrderProofs<>(both, b)) {
            if (!proofs.sameSources(full, "plate", Set.of("dust"), Set.of()) ||
                    proofs.sameSources(reverse, "plate", Set.of("dust"), Set.of()) ||
                    proofs.sameSources(full, "dust", Set.of("plate"), Set.of()) ||
                    proofs.sameSources(full, "plate", Set.of("ore"), Set.of()) ||
                    proofs.sameSources(full, "plate", Set.of("dust"), Set.of("A")))
                throw new AssertionError("ordinal source scope changed");
        }
        if (b.reservedBytes() != 0) throw new AssertionError("source proof memory leaked");
    }

    public static void main(String[] args) {
        producerScope();
        for (String mode : args.length == 0 ? "control work restricted supplied catalog".split(" ") : args)
            sample(mode);
    }

    private static void sample(String mode) {
        run(mode, run(mode, -1L));
    }
}
