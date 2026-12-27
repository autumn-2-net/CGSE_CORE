// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** Projection at zero must cover startup refinements without adding another matrix row. */
public final class CountTerminalGuardScopeTest {
    public static void main(String[] args) {
        for (boolean reverse : List.of(false, true)) for (boolean pair : List.of(false, true))
            for (boolean borrow : List.of(false, true)) startup(reverse, pair, borrow);
        wide();
        System.out.println("CountTerminalGuardScopeTest PASS");
    }

    private static void startup(boolean reverse, boolean pair, boolean borrow) {
        var conversion = rule("conversion", "R", Map.of("X", 1L));
        var rules = new ArrayList<GraphRecipe<String>>();
        rules.add(conversion);
        if (pair) rules.add(rule("pair", "S", Map.of("R", 1L, "X", 1L)));
        rules.add(rule("grow", "X", Map.of("X", 2L, "T", 1L)));
        if (reverse) Collections.reverse(rules);
        // Stock can start the original order by converting R. For this private
        // proposal, only one unit of S and the co-product recipe can start X.
        check(new GraphCompiler<>(rules), Map.of("R", 1L), "S", conversion, pair, borrow);
    }

    private static void wide() {
        var source = rule("source", "R", Map.of("A", 1L, "B", 1L));
        var conversion = new GraphRecipe<>("conversion", "host-C", List.of(slot("R"), slot("B")), Map.of("A", 1L));
        var goal = rule("goal", "A", Map.of("T", 1L));
        // A separate alternative cannot be paid. The 8192 keys, one relaxed
        // input and gross production occupy exactly 8192 projection rows.
        var extras = new ArrayList<GraphRecipe.Slot<String>>();
        for (int i = 0; i < 8188; i++) extras.add(slot("F" + i));
        var other = new GraphRecipe<>("other", "host-other", extras, Map.of("T", 1L));
        check(new GraphCompiler<>(List.of(source, conversion, goal, other)), Map.of(), "R", conversion, true, true);
    }

    private static GraphRecipe.Slot<String> slot(String material) { return new GraphRecipe.Slot<>(material, 1); }

    private static GraphRecipe<String> rule(String id, String input, Map<String, Long> outputs) {
        return new GraphRecipe<>(id, "host-" + id, List.of(slot(input)), outputs);
    }

    private static void check(GraphCompiler<String> compiler, Map<String, Long> stock, String raw,
                              GraphRecipe<String> omit, boolean possible, boolean borrow) {
        var budget = new PlanningBudget(0, 4_000_000, 32L << 20, () -> false, System::nanoTime);
        try (var proof = RecipeCountModel.forProofs(compiler, "T", 1, stock, Map.of(), Set.of(), Set.of(), true, budget);
             var trial = new CountDemandSearch<>(compiler, "T", 1, stock, Set.of(raw), Map.of(), Set.of(),
                     true, true, budget, System.nanoTime()).terminalBoundary(Set.of(), 2_000_000)) {
            trial.avoidConversion(omit);
            if (borrow) trial.borrow(Objects.requireNonNull(proof));
            while (!trial.step()) {}
            var plan = trial.result();
            if (possible != (plan != null)) throw new AssertionError("Wrong restricted witness for " + raw);
            if (plan != null) {
                if (plan.recipes().containsKey(omit.id()) || !plan.missingExact().equals(Map.of(raw, BigInteger.ONE)))
                    throw new AssertionError("Used omitted conversion or wrong payment");
                PlanVerifier.verify(plan.fundedForVerification());
                PlanVerifier.verifyRuntimeInventory(plan.fundedForVerification());
            }
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("Leaked projected rows");
    }
}
