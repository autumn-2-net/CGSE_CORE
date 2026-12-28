// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.cgse.core.GraphJobRuntime.Backend;
import org.cgse.core.JitMachineSimulation.Costs;
import org.cgse.core.JitMachineSimulation.Provider;

/** A single delivery cannot start a whole fan-out of independent consumers. */
public final class JitSharedSupplyTest {
    public static void main(String[] args) {
        for (int width : new int[] {32, 256, 2048}) {
            for (int burst : new int[] {1, 8}) run(width, burst);
        }
        for (int width : new int[] {32, 512, 1024}) {
            run(width, 1, 3, true);
            run(width, 1, 0, false);
            run(width, 1, 0, true);
        }
        // Same real machine, distinct bindings. The source delivers one
        // unit every 17 ticks and the shared slot frees in 3. No two
        // payable consumers can ever be competing for that slot.
        for (int units : new int[] {1, 3}) {
            run(256, 1, units, false, true, -1);
            run(256, 1, units, false, true, 19);
        }
        System.out.println("JitSharedSupplyTest PASS");
    }

    private static void run(int width, int burst) {
        run(width, burst, 1, false);
    }

    private static void run(int width, int burst, int fixed, boolean additional) {
        run(width, burst, fixed, additional, false, -1);
    }

    private static void run(int width, int burst, int fixed, boolean additional, boolean shared, int restore) {
        var stock = new LinkedHashMap<String, Long>();
        var random = new java.util.SplittableRandom(34052771L + width);
        long demand = 0;
        var recipes = new LinkedHashMap<String, GraphRecipe<String>>();
        var providers = new LinkedHashMap<String, Provider>();
        var steps = new ArrayList<PlanStep>();
        recipes.put("source", new GraphRecipe<>("source", "source",
                List.of(new GraphRecipe.Slot<>("ore", 1)), Map.of("shared", 1L)));
        providers.put("source", new Provider("source", 1, burst, n -> 17, 0));
        for (int i = 0; i < width; i++) {
            String id = "p" + i;
            int units = fixed == 0 ? random.nextInt(2, 7) : fixed;
            demand += units;
            var inputs = new ArrayList<GraphRecipe.Slot<String>>();
            inputs.add(new GraphRecipe.Slot<>("shared", units));
            if (additional) {
                inputs.add(new GraphRecipe.Slot<>("side" + i, 17));
                stock.put("side" + i, 17L);
            }
            recipes.put(id, new GraphRecipe<>(id, id, inputs, Map.of("target", 1L)));
            providers.put(id, new Provider(shared ? "machine" : id, 3));
            steps.add(new PlanStep.Batch(id, 1));
        }
        steps.add(0, new PlanStep.Batch("source", demand));
        stock.put("ore", demand);
        var plan = new GraphPlan<>("target", width, false, new PlanStep.Sequence(steps), recipes,
                stock, Map.of(), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
        PlanVerifier.verify(plan);
        var host = new JitMachineSimulation(plan, Backend.JIT_GRAPH, providers);
        var result = host.run(32, Math.toIntExact(demand * 100), restore, true, Costs.ZERO);
        long deliveries = (demand + burst - 1) / burst;
        System.out.printf("width=%d burst=%d demand=%d side=%b ticks=%d checks=%d probes=%d dispatches=%d%n",
                width, burst, demand, additional, result.ticks(), result.checks(), result.probes(), result.dispatches());
        if (!result.refunds().isEmpty() || result.dispatches() != width + deliveries)
            throw new AssertionError("wrong settlement " + result);
        if (shared) {
            var machine = result.machines().get("machine");
            if (machine.peak() != 1 || machine.busy() != 3L * width || machine.pushes() != width)
                throw new AssertionError("shared service " + machine);
        }
        if (result.ticks() != deliveries * 17 + 3)
            throw new AssertionError("unnecessary delay " + result.ticks());
        // Each logical tick can end in an empty poll. A delivery may also
        // encounter one depleted queue, retry its provider and probe for work.
        if (result.checks() > result.ticks() + 2L * width + 10 * deliveries)
            throw new AssertionError("rescanned waiting consumers " + result.checks());
    }
}
