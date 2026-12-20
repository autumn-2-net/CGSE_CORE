// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.List;
import java.util.Map;

import org.cgse.core.GraphJobRuntime.Backend;
import org.cgse.core.JitMachineSimulation.Costs;
import org.cgse.core.JitMachineSimulation.Dispatch;
import org.cgse.core.JitMachineSimulation.Provider;

/** A downsized machine drains prior grants. Check the virtual clock against individual slot-ticks. */
public final class JitCapacityChangeTest {
    private static final int[] AT = {3, 28, 57, 61, 72, 105, 154};
    private static final int[] SLOTS = {0, 1, 2, 0, 2, 1, 2};

    public static void main(String[] args) {
        for (var backend : Backend.values()) {
            for (int restore : new int[] {-1, 6, 20, 45, 73}) {
                var slow = simulate(backend, restore, false);
                var fast = simulate(backend, restore, true);
                if (!slow.equals(fast)) throw new AssertionError("clock changed dispatches " + slow + " vs " + fast);
            }
        }
        System.out.println("JitCapacityChangeTest PASS");
    }

    private static List<Dispatch> simulate(Backend backend, int restore, boolean fast) {
        var recipe = new GraphRecipe<>("p", "p", List.of(new GraphRecipe.Slot<>("r", 1)), Map.of("out", 1L));
        var plan = new GraphPlan<>("out", 19, false, new PlanStep.Batch("p", 19), Map.of("p", recipe),
                Map.of("r", 19L), Map.of(), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
        var sim = new JitMachineSimulation(plan, backend, Map.of("p", new Provider("pool", 2, 1, n -> 20, 0)));
        var trace = sim.traceDispatches();
        for (int i = 0; i < AT.length; i++) sim.slotsAt("pool", AT[i], SLOTS[i]);
        var result = sim.run(16, 600, restore, fast, Costs.ZERO);
        var machine = result.machines().get("pool");
        int free = 0, available = 2, next = 0;
        for (int t = 0; t < machine.finish(); t++) {
            if (next < AT.length && AT[next] == t) available = SLOTS[next++];
            int active = 0;
            for (var d : trace) {
                if (t >= d.tick() && t < d.tick() + d.duration()) active++;
                if (t == d.tick() && active > available) throw new AssertionError("overbooked machine " + d);
            }
            free += Math.max(0, available - active);
        }
        if (machine.busy() != 380 || machine.idle() != free || trace.size() != 19 ||
                trace.get(0).tick() != 0 || trace.get(1).tick() != 0 || trace.get(2).tick() < 28 ||
                (fast && result.skippedTicks() == 0))
            throw new AssertionError(backend + " restore " + restore + " " + machine + " trace " + trace);
        return trace;
    }
}
