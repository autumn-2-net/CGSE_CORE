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

/** A conditional quote remains optional on a known executable order. */
public final class SupplyOpeningTest {
    public static void main(String[] args) {
        long opening = exercise(true, false, 60_000_000);
        exercise(true, true, 60_000_000);
        exercise(false, false, opening);
    }

    private static long exercise(boolean previews, boolean cancel, long allowance) {
        // Each raw feed has two alternative product mixes. Set the shipment
        // from a legal per-unit routing so a paid word cannot prove shortage.
        var rng = new Random(9043);
        var recipes = new ArrayList<GraphRecipe<String>>();
        var stock = new LinkedHashMap<String, Long>();
        var shipment = new LinkedHashMap<String, Long>();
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

        var budget = new PlanningBudget(0, allowance, 128L << 20, () -> false, System::nanoTime);
        var work = new GraphPlanner<>(new GraphCompiler<>(recipes))
                .begin("machine", 1, stock, false, true, budget).missingPreview(previews);
        PlanningSnapshot<String> snapshot;
        try {
            // Compare both preview settings over the measured cost of the
            // first visible word. Neither setting can prove this order short.
            boolean done;
            do {
                done = work.step();
                snapshot = work.latest();
                if (snapshot.status().originalInfeasible()) throw new AssertionError("Unfounded stock proof");
                var plan = snapshot.plan();
                if (plan == null) continue;
                if (!plan.status().executable() && (!previews || !plan.status().conditionalPreview()))
                    throw new AssertionError("unexpected payment " + plan.status());
                break;
            } while (!done);
            if (previews && snapshot.plan() == null) throw new AssertionError("no checked bill or paid word");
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
        if (snapshot.plan() != null) {
            verify(snapshot.plan(), stock);
            for (var option : snapshot.plan().alternatives()) verify(option, stock);
        }
        System.out.println("previews=" + previews + " cancelled=" + cancel + " work=" + budget.searchWork());
        return budget.searchWork();
    }

    private static void verify(GraphPlan<String> plan, Map<String, Long> stock) {
        var required = PlanVerifier.initialExact(plan.steps(), plan.recipes(), "machine", 1, plan.seeds());
        var bill = new LinkedHashMap<String, BigInteger>();
        required.forEach((key, count) -> {
            if (!stock.containsKey(key)) throw new AssertionError("nonterminal payment " + key);
            var gap = count.subtract(BigInteger.valueOf(stock.get(key)));
            if (gap.signum() > 0) bill.put(key, gap);
        });
        if (!bill.equals(plan.missingExact())) throw new AssertionError("incorrect opening bill");
        PlanVerifier.verifyRuntimeInventory(plan.status().executable() ? plan : plan.fundedForVerification());
    }
}
