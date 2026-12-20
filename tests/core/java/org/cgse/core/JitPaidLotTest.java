// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import org.cgse.core.JitMachineSimulation.Costs;
import org.cgse.core.JitMachineSimulation.Provider;
import org.cgse.core.JitMachineSimulation.Pump;

/** A bulk sink sharing a slot with the producer of its next feed must not
 * keep jumping the queue with fragments of a previously observed full lot. */
public final class JitPaidLotTest {
    public static void main(String[] args) {
        checkLine(7, 17, 27, 11, 4, 4, false);
        checkLine(3, 15, 23, 14, 1, 8, true);
        for (int width : new int[] {1, 3, 7})
            for (int duration : new int[] {6, 13})
                for (int slots = 1; slots <= 2; slots++) sharedRelay(width, duration, slots);
        System.out.println("JitPaidLotTest PASS");
    }

    private static GraphRecipe<String> recipe(String id, String input, Map<String, Long> outputs) {
        return new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>(input, 1)), new TreeMap<>(outputs));
    }

    // A unit-only stage and a row of larger stages reuse one machine.
    // Releasing the first item downstream on every return forces the
    // whole row to pay for one grant per item.
    private static void sharedRelay(int width, int duration, int slots) {
        int turns = 18;
        int batch = 6;
        var recipes = new LinkedHashMap<String, GraphRecipe<String>>();
        var providers = new LinkedHashMap<String, Provider>();
        var line = new Provider("cell", slots, batch, n -> duration, 0);
        recipes.put("P", recipe("P", "x", Map.of("T", 1L)));
        providers.put("P", line);
        recipes.put("Q", recipe("Q", "x", Map.of("y", 1L)));
        providers.put("Q", new Provider("cell", slots, 1, n -> duration, 0));
        var body = new ArrayList<PlanStep>();
        body.add(new PlanStep.Batch("Q", 3));
        body.add(new PlanStep.Batch("P", 1));
        String input = "y";
        for (int i = 1; i <= width; i++) {
            String stage = "C" + i;
            String out = "y" + i;
            recipes.put(stage, recipe(stage, input, Map.of(out, 1L)));
            providers.put(stage, line);
            body.add(new PlanStep.Batch(stage, 3));
            input = out;
        }
        recipes.put("R", recipe("R", input, Map.of("x", 2L)));
        providers.put("R", line);
        body.add(new PlanStep.Batch("R", 3));
        var order = new PlanStep.Repeat(new PlanStep.Sequence(body), turns);
        var plan = new GraphPlan<>("T", turns, false, order, recipes, Map.of("x", 12L),
                Map.of(), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
        PlanVerifier.verify(plan);
        PlanVerifier.verifyRuntimeInventory(plan);
        var host = new JitMachineSimulation(plan, GraphJobRuntime.Backend.JIT_GRAPH, providers);
        var result = host.run(4, 10000, -1, true, Costs.ZERO, Pump.AFTER, 2);
        if (!result.refunds().equals(Map.of("x", 12L + 2L * turns)))
            throw new AssertionError("wrong relay remainder " + result.refunds());

        // All counts divide evenly. Charge one grant for each Q, one
        // per batch of P and one per batch at each relay including R.
        long minimum = 3L * turns + turns / batch + (width + 1L) * (3 * turns / batch);
        if (2 * result.dispatches() > 3 * minimum || 2L * result.ticks() * slots > 3 * minimum * duration)
            throw new AssertionError("relay fragmented " + result.dispatches() + " ticks " + result.ticks());
    }

    private static void checkLine(int initialSink, int seed, int turns, int duration,
                                  int returnBatch, int budget, boolean compressed) {
        var recipes = new TreeMap<>(Map.of("P", recipe("P", "x", Map.of("T", 1L)),
                "Q", recipe("Q", "x", Map.of("y", 1L)),
                "R", recipe("R", "y", Map.of("x", 4L, "T", 1L))));
        var providers = Map.of("P", new Provider("shared", 1, 6, n -> duration, 0),
                "Q", new Provider("shared", 4), "R", new Provider("return", 1, returnBatch, n -> 6, 0));
        var turn = new PlanStep.Sequence(List.of(new PlanStep.Batch("Q", 4),
                new PlanStep.Batch("P", 6), new PlanStep.Batch("R", 4)));
        var order = new ArrayList<PlanStep>();
        order.add(new PlanStep.Batch("P", initialSink));
        if (compressed) order.add(new PlanStep.Repeat(turn, turns));
        else for (int i = 0; i < turns; i++) order.add(turn);

        // Each turn needs ten x before returning sixteen. A paid advance
        // may use currently surplus x; it must also leave the cycle viable.
        var plan = new GraphPlan<>("T", initialSink + 10L * turns, false, new PlanStep.Sequence(order),
                recipes, Map.of("x", (long) initialSink + seed), Map.of(), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
        PlanVerifier.verify(plan);
        PlanVerifier.verifyRuntimeInventory(plan);
        var host = new JitMachineSimulation(plan, GraphJobRuntime.Backend.JIT_GRAPH, providers);
        var trace = host.traceDispatches();
        var result = host.run(budget, 5000, -1, true, Costs.ZERO, Pump.AFTER, 2);
        if (!result.refunds().equals(Map.of("x", seed + 6L * turns)))
            throw new AssertionError("imbalance " + result.refunds());

        // The mandatory work on the single shared slot gives a lower bound
        // independent of scheduler versions, wall time and return ordering.
        long lots = turns + (initialSink + 5L) / 6;
        long ticks = 16L * turns + duration * lots;
        long pushes = trace.stream().filter(d -> d.recipe().equals("P")).count();
        if (pushes * 4 > lots * 5 || result.ticks() * 2L > ticks * 3)
            throw new AssertionError("fragmented lots " + pushes + " ticks " + result.ticks());
    }
}
