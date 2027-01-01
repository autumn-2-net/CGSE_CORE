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
                PlanningStatus.refill(false), 0, 0);
        PlanVerifier.verify(plan.fundedForVerification());
        return plan;
    }

    private static GraphCompiler<String> compiler(boolean allowTrade) {
        return new GraphCompiler<>(allowTrade ? List.of(ORIGINAL, SUPPLIED, PURCHASE) : List.of(ORIGINAL, SUPPLIED));
    }

    private static void check(GraphPlan<String> winner, long seen) {
        System.out.println("firstPaid=" + seen + " primary=" + winner.status() + " seed=" + winner.seeds() +
                " bill=" + winner.missingExact() + " alternatives=" + winner.alternatives().size());
        if (!winner.status().executable() || !winner.missingExact().isEmpty() || !winner.initialExact().keySet().equals(Set.of("A"))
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
                    if (seen == 0 && search.result().status().executable()) seen = budget.nodes();
                }
                winner = search.result();
            }
        } else {
            try (var search = new SeedOptimization<>(compiler, original(), STOCK, Map.of(), Set.of(), Set.of(),
                    true, budget, mode.equals("flex"))) {
                while (!search.step()) {
                    if (seen == 0 && search.result().status().executable()) seen = budget.nodes();
                }
                winner = search.result();
            }
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("unreleased seed search");
        check(winner, seen);
    }

    public static void main(String[] args) {
        for (String mode : List.of("control", "optimize", "flex", "portfolio")) primary(mode);
    }
}
