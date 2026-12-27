// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;

/** The first returned key is made by every pool, the last by just one. */
public final class JitMixedPrefixWakeTest {
    public static void main(String[] args) {
        for (boolean markerFirst : new boolean[]{false, true}) {
            checkLine(markerFirst, false, -1);
            checkLine(markerFirst, true, -1);
            checkLine(markerFirst, false, 1);
        }
    }

    private static void checkLine(boolean markerFirst, boolean blocked, int reload) {
        var rules = new LinkedHashMap<String, GraphRecipe<String>>();
        var stock = new LinkedHashMap<String, Long>();
        var refund = new LinkedHashMap<String, Long>();
        var steps = new ArrayList<PlanStep>();
        var machines = new LinkedHashMap<String, JitMachineSimulation.Provider>();
        for (int i = 0; i < 4; ++i) {
            String name = "make" + i, raw = "raw" + i, marker = "side" + i;
            var outputs = new LinkedHashMap<String, Long>();
            outputs.put(markerFirst ? marker : "out", 1L);
            outputs.put(markerFirst ? "out" : marker, 1L);
            rules.put(name, new GraphRecipe<>(name, name, List.of(new GraphRecipe.Slot<>(raw, 1)), outputs));
            machines.put(name, new JitMachineSimulation.Provider("machine" + i % 2, 1));
            stock.put(raw, 4L);
            refund.put(marker, 4L);
            steps.add(new PlanStep.Batch(name, 4));
        }
        var plan = new GraphPlan<>("out", 16, false, new PlanStep.Sequence(steps), rules, stock,
                Map.of(), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
        PlanVerifier.verify(plan);
        var sim = new JitMachineSimulation(plan, GraphJobRuntime.Backend.JIT_GRAPH, machines);
        if (blocked) for (String name : List.of("machine0", "machine1")) {
            sim.slotsAt(name, 1, 0);
            sim.slotsAt(name, 9, 1);
        }
        var result = sim.run(128, 96, reload);
        if (result.dispatches() != 16 || result.receipts() != 32 || !result.refunds().equals(refund))
            throw new AssertionError("incorrect dispatch or material settlement");
        // Each machine owns exactly eight unit jobs. Both have all raw
        // materials at tick zero and one new free slot on every return.
        if (!blocked && reload < 0 && result.ticks() != 8)
            throw new AssertionError("idle slots with immediate work, finished at " + result.ticks());
        if (blocked && result.ticks() < 16) throw new AssertionError("bypassed busy capacity");
    }
}