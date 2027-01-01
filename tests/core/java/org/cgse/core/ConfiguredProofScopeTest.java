// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** A conservative reserve for unknown host capacity is not a lower bound on actual per-push charges. */
public final class ConfiguredProofScopeTest {
    private static final GraphRecipe<String> MAKE = new GraphRecipe<>("make", "make", List.of(
            new GraphRecipe.Slot<>("raw", 1, 0), new GraphRecipe.Slot<>("card", 1, 1, true)), Map.of("part", 1L));
    private static final GraphRecipe<String> CARD = new GraphRecipe<>("card", "card", List.of(
            new GraphRecipe.Slot<>("wire", 1, 0)), Map.of("card", 1L));

    public static void main(String[] args) {
        for (String name : args.length == 0 ? new String[]{"direct", "upstream", "preview", "plain", "funded"} : args)
            run(name);
    }

    private static void push(GraphRecipe<String> recipe, long runs, Map<String, Long> stock) {
        var demand = recipe.dispatchInputs(runs);
        if (recipe == MAKE && !demand.equals(Map.of("raw", runs, "card", 1L)))
            throw new AssertionError("Host's physical batch contract changed");
        demand.forEach((key, units) -> {
            if (stock.merge(key, -units, Long::sum) < 0) throw new AssertionError("Unfunded " + key);
        });
        recipe.dispatchOutputs(runs).forEach((key, units) -> stock.merge(key, units, Long::sum));
    }

    private static void run(String name) {
        boolean upstream = name.equals("upstream"), plain = name.equals("plain"), preview = name.equals("preview");
        boolean funded = name.equals("funded");
        int amount = 2;
        var stock = Map.of("raw", plain ? 1L : 2L, upstream ? "wire" : "card", funded ? 2L : 1L);
        var plainMake = new GraphRecipe<>("plain", "plain", List.of(new GraphRecipe.Slot<>("raw", 1)), Map.of("part", 1L));
        var sources = plain ? List.of(plainMake) : upstream ? List.of(CARD, MAKE) : List.of(MAKE);
        if (!plain) {
            var witness = new LinkedHashMap<>(stock);
            if (upstream) push(CARD, 1, witness);
            push(MAKE, amount, witness);
            if (witness.get("part") != amount) throw new AssertionError("Invalid physical witness");
        }
        var b = new PlanningBudget(0, 1_000_000, 1_000_000, 0, 64L << 20, () -> false, System::nanoTime);
        var work = new GraphPlanningWork<>(new GraphCompiler<>(sources), "part", amount, stock, Set.of(), Map.of(),
                false, true, b, GraphMode.FULL).missingPreview(preview);
        try {
            while (!work.step()) {}
            var plan = work.result();
            if (preview && !plan.status().conditionalPreview() && !plan.status().executable())
                throw new AssertionError("Expected a conditional bill or a funded witness");
            if (!preview && !plan.missingExact().isEmpty())
                throw new AssertionError("Unrequested refill " + plan.missingExact());
            if (plain) {
                if (!work.originalProofComplete() || plan.status().proof() != PlanningStatus.Proof.INFEASIBLE)
                    throw new AssertionError("Lost ordinary terminal lower bound");
            } else {
                if (work.originalProofComplete() || plan.status().proof() == PlanningStatus.Proof.INFEASIBLE)
                    throw new AssertionError("Physical one-push witness contradicted: " + b.diagnostics());
                if (funded && !plan.status().executable()) throw new AssertionError("Lost funded configuration");
                if (plan.status().executable()) {
                    PlanVerifier.verify(plan);
                    if (plan.initial().getOrDefault("card", 0L) < amount) throw new AssertionError("Weakened dispatch reserve");
                }
                if (!plan.missingExact().isEmpty()) PlanVerifier.verify(plan.fundedForVerification());
            }
        } finally { work.close(); }
        if (b.reservedBytes() != 0) throw new AssertionError("Leaked reservation " + b.reservedBytes());
    }
}
