// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;

/** Seed quality cannot outrank avoiding a real material purchase. */
public final class SeedIncumbentRetentionTest {
    private static final Map<String, Long> STOCK = Map.of("A", 8L);
    private static final GraphRecipe<String> ORIGINAL = rule("original", 8, true);
    private static final GraphRecipe<String> SUPPLIED = rule("supplied", 4, false);
    private static final GraphRecipe<String> PURCHASE = rule("purchase", 1, true);

    private static GraphRecipe<String> rule(String id, long seed, boolean additional) {
        var slots = new ArrayList<GraphRecipe.Slot<String>>();
        slots.add(new GraphRecipe.Slot<>("A", seed));
        if (additional) slots.add(new GraphRecipe.Slot<>("R", 1));
        return new GraphRecipe<>(id, id, slots, Map.of("T", 1L, "A", seed));
    }

    private static GraphPlan<String> original() {
        var plan = new GraphPlan<>("T", 1, true, new PlanStep.Batch(ORIGINAL.id(), 1),
                Map.of(ORIGINAL.id(), ORIGINAL), Map.of("A", 8L, "R", 1L), STOCK, Map.of("R", 1L),
                GraphPlan.Result.MISSING_INPUT, 0, 0);
        PlanVerifier.verify(plan.fundedForVerification());
        return plan;
    }

    private static GraphCompiler<String> compiler(boolean allowTrade) {
        return new GraphCompiler<>(allowTrade ? List.of(ORIGINAL, SUPPLIED, PURCHASE) : List.of(ORIGINAL, SUPPLIED));
    }

    private static void check(GraphPlan<String> winner, long seen) {
        System.out.println("firstPaid=" + seen + " primary=" + winner.result() + " seed=" + winner.seeds() +
                " bill=" + winner.missingExact() + " alternatives=" + winner.alternatives().size());
        if (!winner.feasible() || !winner.missingExact().isEmpty() || !winner.initialExact().keySet().equals(Set.of("A"))
                || winner.initial().get("A") > 8L || !winner.recipes().containsKey(SUPPLIED.id()))
            throw new AssertionError("a smaller startup loan discarded an entirely paid production");
        PlanVerifier.verify(winner);
    }

    private static void primary(String mode) {
        var budget = new PlanningBudget(0, 2_000_000, () -> false);
        var compiler = compiler(!mode.equals("control"));
        long seen = 0;
        GraphPlan<String> winner;
        if (mode.equals("portfolio")) {
            try (var search = new SeedPortfolio<>(compiler, original(), STOCK, Map.of(), Set.of(), Set.of(), true, budget)) {
                while (!search.step()) {
                    if (seen == 0 && search.result().feasible()) seen = budget.nodes();
                }
                winner = search.result();
            }
        } else {
            try (var search = new SeedOptimization<>(compiler, original(), STOCK, Map.of(), Set.of(), Set.of(),
                    true, budget, mode.equals("flex"))) {
                while (!search.step()) {
                    if (seen == 0 && search.result().feasible()) seen = budget.nodes();
                }
                winner = search.result();
            }
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("unreleased seed search");
        check(winner, seen);
    }

    private static void partialProof(String mode) {
        var recipes = new GraphCompiler<>(List.of(ORIGINAL));
        var sample = new PlanningBudget(0, 2_000_000, () -> false);
        try (var probe = new SeedOptimization<>(recipes, original(), STOCK, Map.of(), Set.of(), Set.of(), true, sample)) {
            while (!probe.cardinalityProven() && !probe.step()) {}
            if (!probe.cardinalityProven() || probe.lowerBound() != 1) throw new AssertionError("cardinality control");
        }
        var budget = new PlanningBudget(0, sample.nodes() + 1, () -> false);
        GraphPlan<String> retained;
        try (var search = new SeedOptimization<>(recipes, original(), STOCK, Map.of(), Set.of(), Set.of(), true, budget)) {
            try {
                while (!search.step()) {
                    if (mode.equals("pause") && search.cardinalityProven()) break;
                }
                if (mode.equals("cut")) throw new AssertionError("missed request cutoff");
            } catch (PlanningBudget.Exhausted stop) {
                if (!mode.equals("cut") || stop.limit() != PlanningBudget.Limit.SEARCH_LIMIT) throw stop;
            }
            retained = search.result();
        }
        var proof = retained.seedOptimality();
        System.out.println(mode + " provedAt=" + sample.nodes() + " work=" + budget.nodes() + " proof=" + proof);
        if (proof == null || !proof.cardinalityProven() || proof.lowerTypeBound() != 1 || proof.quantitiesParetoProven())
            throw new AssertionError("lost closed cardinality or overclaimed incomplete quantity search");
        if (budget.reservedBytes() != 0 || sample.reservedBytes() != 0) throw new AssertionError("unreleased seed proof");
    }

    public static void main(String[] args) {
        for (String mode : args.length == 0 ? new String[]{"control", "optimize", "flex", "portfolio", "pause", "cut"} : args) {
            switch (mode) {
                case "pause", "cut" -> partialProof(mode);
                default -> primary(mode);
            }
        }
    }
}
