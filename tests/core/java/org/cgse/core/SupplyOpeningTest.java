// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.CancellationException;

/** A checked bill is observable before price refinement returns to the owner. */
public final class SupplyOpeningTest {
    public static void main(String[] args) throws Exception {
        exercise(true, false);
        exercise(true, true);
        exercise(false, false);
    }

    private static void exercise(boolean previews, boolean cancel) throws Exception {
        // Each raw feed has two alternative product mixes. Set the shipment
        // from a legal per-unit routing so a paid word cannot prove shortage.
        var rng = new Random(9043);
        var recipes = new ArrayList<GraphRecipe<String>>();
        var stock = new LinkedHashMap<String, Long>();
        var shipment = new LinkedHashMap<String, Long>();
        // Reach the shared large-catalog price pass before scalar balancing.
        for (int i = 0; i < 100; i++) {
            String input = "ore" + i;
            int limit = 1 + rng.nextInt(4);
            stock.put(input, (long) limit);
            var rates = rng.ints(6, 1, 97).toArray();
            for (int route = 0; route < 2; route++) {
                var outputs = new LinkedHashMap<String, Long>();
                outputs.put("seal" + i, 1L);
                for (int j = 0; j < 6; j++)
                    outputs.put("part" + j + "_" + route, (long) rates[j]);
                String id = "feed" + i + "_" + route;
                recipes.add(new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>(input, 1)), outputs));
            }
            for (int k = 0; k < limit; k++)
                recipes.get(2 * i + rng.nextInt(2)).outputs().forEach((key, n) -> shipment.merge(key, n, Long::sum));
        }
        var slots = new ArrayList<GraphRecipe.Slot<String>>();
        shipment.forEach((key, n) -> slots.add(new GraphRecipe.Slot<>(key, n)));
        recipes.add(new GraphRecipe<>("ship", "ship", slots, Map.of("machine", 1L)));

        var budget = new PlanningBudget(0, 60_000_000, 128L << 20, () -> false, System::nanoTime);
        var work = new GraphPlanner<>(new GraphCompiler<>(recipes))
                .begin("machine", 1, stock, false, true, budget).missingPreview(previews);
        var supply = GraphPlanningWork.class.getDeclaredField("supplySearch");
        supply.setAccessible(true);
        PlanningSnapshot<String> snapshot;
        try {
            // Stop at the first replay event, independent of the work clock
            // or the number of steps taken by the optional price pass.
            while (true) {
                if (work.step()) throw new AssertionError("Missing the in-flight price pass");
                var child = (CountSupplySearch<?>) supply.get(work);
                if (child == null || !PlanRetention.preview(child.result())) continue;
                snapshot = work.latest();
                if (snapshot.originalInfeasible()) throw new AssertionError("Unfounded stock proof");
                if (!previews) {
                    if (snapshot.plan() != null) throw new AssertionError("Disabled preview escaped");
                } else if (!PlanRetention.sameWitness(child.result(), snapshot.plan()) ||
                        !snapshot.plan().conditionalPreview() || !snapshot.plan().alternatives().isEmpty()) {
                    throw new AssertionError("A verified bill stayed private");
                }
                break;
            }
            if (cancel) {
                budget.cancel();
                try {
                    work.step();
                    throw new AssertionError("Missing cancellation");
                } catch (CancellationException expected) {}
            }
        } finally {
            work.close();
        }
        if (budget.reservedBytes() != 0 || snapshot != work.latest())
            throw new AssertionError("Closing the price pass leaked memory or changed the receipt");
        if (previews) {
            var p = snapshot.plan();
            p.initialExact().forEach((key, count) -> {
                var paid = p.missingExact().getOrDefault(key, BigInteger.ZERO);
                if (!stock.containsKey(key) || count.compareTo(paid.add(BigInteger.valueOf(stock.get(key)))) > 0)
                    throw new AssertionError("Nonterminal or unfunded payment");
            });
            PlanVerifier.verify(new GraphPlan<>(p.target(), p.amount(), p.preserveSeeds(), p.steps(), p.recipes(),
                    p.initialExact(), p.seeds(), Map.of(), GraphPlan.Result.FEASIBLE, p.searchNodes(), p.planningNanos()));
        }
    }
}
