// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;

import static org.cgse.core.CapturedProof.Claim.*;

/** The startup loan is real. No price on net production can prove it essential. */
public final class CapturedReturnedStockTest {
    public static void main(String[] args) {
        for (int n : new int[]{8, 32, 128}) {
            for (boolean reverse : new boolean[]{false, true}) {
                check(n, reverse);
            }
        }
    }

    private static void check(int n, boolean reverse) {
        int raw = 0, tool = n + 1;
        var entries = new ArrayList<CapturedCatalog.Entry<Integer>>();
        var recipes = new LinkedHashMap<String, GraphRecipe<Integer>>();
        var steps = new ArrayList<PlanStep>();
        // The supplied word carries the tool through the first operation.
        // A second route bypasses the tool. Both routes need the raw input.
        for (int i = 0; i <= n; i++) {
            String id = "r" + i;
            var slots = new ArrayList<GraphRecipe.Slot<Integer>>();
            var inputs = new ArrayList<CapturedRecipe.Input<Integer>>();
            for (int key : i == 0 ? new int[]{raw, tool} : new int[]{i == n ? raw : i}) {
                slots.add(new GraphRecipe.Slot<>(key, 1, slots.size()));
                inputs.add(new CapturedRecipe.Input<>(1, List.of(new CapturedRecipe.Candidate<>(
                        new CapturedRecipe.Amount<>(key, 1), null, false))));
            }
            var out = i == 0 ? Map.of(1, 1L, tool, 1L) : Map.of(i == n ? 1 : i + 1, 1L);
            if (i < n) {
                recipes.put(id, new GraphRecipe<>(id, id, slots, out));
                steps.add(new PlanStep.Batch(id, 1));
            }
            var outputs = out.entrySet().stream().map(e -> new CapturedRecipe.Amount<>(e.getKey(), e.getValue())).toList();
            entries.add(new CapturedCatalog.Entry<>(id, id, new CapturedRecipe<>(inputs, outputs, true, false)));
        }
        if (reverse) Collections.reverse(entries);
        var paid = Map.of(raw, 1L, tool, 1L);
        var plan = new GraphPlan<>(n, 1, false, new PlanStep.Sequence(steps), recipes,
                paid, Map.of(tool, 1L), paid, GraphPlan.Result.MISSING_INPUT, 0, 0);
        PlanVerifier.verify(new GraphPlan<>(n, 1, false, plan.steps(), recipes,
                paid, plan.seeds(), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0));
        var order = new CapturedBounds.Order<>(n, 1, Map.of(), Set.of(), Map.of(), false);
        // Linear service for a linear chain. A speculative dense or revised
        // price proof of the unnecessary tool would exhaust this account.
        var account = new PlanningBudget(0, 256L * n, 16L << 20, () -> false, System::nanoTime);
        try (var proof = new CapturedCertification<>(entries, order, plan, account)) {
            while (!proof.step()) {}
            var facts = proof.paid();
            if (!facts.has(ORIGINAL_INFEASIBLE) || facts.has(REFILL_PARETO) || facts.has(REFILL_TYPES))
                throw new AssertionError("Wrong proof scope " + facts.claims());
        }
        if (account.reservedBytes() != 0) throw new AssertionError("Leaked proof state");
    }
}
