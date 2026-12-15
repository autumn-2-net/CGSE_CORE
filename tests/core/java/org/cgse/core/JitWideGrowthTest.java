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
import org.cgse.core.JitMachineSimulation.Pump;

/** Width must grow with the returned stock, even when the first transfer had only one token. */
public final class JitWideGrowthTest {
    public static void main(String[] args) {
        int stages = 65, rounds = 8, runs = (1 << rounds) - 1;
        var rules = new LinkedHashMap<String, GraphRecipe<String>>();
        var providers = new LinkedHashMap<String, Provider>();
        var body = new ArrayList<PlanStep>();
        for (int i = 0; i < stages; i++) {
            String key = "t" + i;
            var outputs = i == stages - 1 ? Map.of("t0", 2L, "out", 1L) : Map.of("t" + (i + 1), 1L);
            rules.put(key, new GraphRecipe<>(key, key, List.of(new GraphRecipe.Slot<>(key, 1)), outputs));
            providers.put(key, new Provider(key, 1, runs, n -> 1, 0));
            body.add(new PlanStep.Batch(key, 1));
        }
        var initial = Map.of("t0", 1L);
        var plan = new GraphPlan<>("out", runs, true, new PlanStep.Repeat(new PlanStep.Sequence(body), runs),
                rules, initial, initial, Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
        boolean slow = false;
        for (var pump : Pump.values()) for (int restore : new int[]{-1, 97}) {
            var sim = new JitMachineSimulation(plan, Backend.JIT_GRAPH, providers);
            var trace = sim.traceDispatches();
            var result = sim.run(8, stages * runs + 10, restore, true, Costs.ZERO, pump, 0);
            if (!result.refunds().equals(Map.of("t0", runs + 1L)) || result.peakFlights() < 1)
                throw new AssertionError("stock or returns");
            var grants = trace.stream().filter(d -> d.recipe().equals("t0")).map(d -> d.runs()).toList();
            System.out.printf("GROWTH pump=%s restore=%d ticks=%d pushes=%d firstGrants=%s%n",
                    pump, restore, result.ticks(), result.dispatches(), grants.stream().limit(rounds).toList());
            slow |= !grants.equals(List.of(1L, 2L, 4L, 8L, 16L, 32L, 64L, 128L)) ||
                    result.ticks() != stages * rounds || result.dispatches() != stages * rounds;
        }
        if (!slow) System.out.println("JitWideGrowthTest PASS");
        else if (!List.of(args).contains("--report-only")) throw new AssertionError("fixed first-wave width");
    }
}
