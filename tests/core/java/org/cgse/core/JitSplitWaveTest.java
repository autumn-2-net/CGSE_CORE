// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

import org.cgse.core.GraphJobRuntime.Backend;
import org.cgse.core.JitMachineSimulation.Costs;
import org.cgse.core.JitMachineSimulation.Provider;
import org.cgse.core.JitMachineSimulation.Pump;
import org.cgse.core.JitMachineSimulation.Result;

/** Receipts from a private splitter wake many different keys before releasing the splitter itself. */
public final class JitSplitWaveTest {
    private static final int DURATION = 20, LOT = 2, WAVES = 16;
    private static final long RUNS = LOT * WAVES;
    private final Map<String, GraphRecipe<String>> recipes = new LinkedHashMap<>();
    private final List<PlanStep> steps = new ArrayList<>();
    private final Map<String, Provider> machines = new LinkedHashMap<>();

    public static void main(String[] args) {
        queue();
        for (int width : new int[]{17, 39, 64}) {
            var sample = new JitSplitWaveTest();
            int depth = width == 64 ? 4 : 2;
            var plan = sample.make(width, depth);
            int budget = (width + 1) / 2;
            var direct = sample.simulate(plan, budget, -1, false, Pump.OFF);
            var compressed = sample.simulate(plan, budget, -1, true, Pump.OFF);
            check(direct.machines().equals(compressed.machines()) && direct.checks() == compressed.checks() &&
                    direct.ticks() == compressed.ticks(), "skipping quiet intervals changed priority");
            for (var result : List.of(direct, sample.simulate(plan, budget, -1, true, Pump.AFTER))) {
                check(result.machines().get("split").idle() == 0, "ready splitter queued behind its products");
                // There is slack for an entire wave between two releases.
                int drain = (plan.recipes().size() + budget - 1) / budget;
                check(result.ticks() <= (WAVES + depth + 1) * DURATION + drain,
                        "lost throughput " + width + " " + result.ticks());
            }
            sample.simulate(plan, budget, DURATION + 2, true, Pump.AFTER);
            // A backlogged queue has no obligation to prioritize the splitter.
            sample.simulate(plan, 2, -1, true, Pump.OFF);
        }
        System.out.println("JitSplitWaveTest PASS");
    }

    private Result simulate(GraphPlan<String> plan, int budget, int restore, boolean events, Pump pump) {
        var host = new JitMachineSimulation(plan, Backend.JIT_GRAPH, machines);
        var result = host.run(budget, 20_000, restore, events, Costs.ZERO, pump, 2, 3);
        check(result.refunds().isEmpty() && result.partialGrants() > 0, "accounting or capacity");
        check(result.dispatches() == WAVES * recipes.size(), "wrong lot count");
        for (var machine : result.machines().values())
            check(machine.peak() == 1 && machine.busy() == WAVES * DURATION, "physical slot occupancy");
        return result;
    }

    private GraphPlan<String> make(int width, int depth) {
        var outputs = new LinkedHashMap<String, Long>();
        var end = new ArrayList<String>();
        for (int i = 0; i < width; i++) outputs.put("s" + i, 1L);
        add("split", List.of("ore"), outputs);
        for (int d = 0; d < depth; d++) {
            for (int i = 0; i < width; i++) {
                String input = d == 0 ? "s" + i : i + "-" + (d - 1);
                String output = i + "-" + d;
                add(output, List.of(input), Map.of(output, 1L));
                if (d + 1 == depth) end.add(output);
            }
        }
        add("join", end, Map.of("out", 1L));
        var plan = new GraphPlan<>("out", RUNS, false, new PlanStep.Sequence(steps), recipes, Map.of("ore", RUNS),
                Map.of(), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
        PlanVerifier.verify(plan);
        PlanVerifier.verifyRuntimeInventory(plan);
        return plan;
    }

    private void add(String id, List<String> inputs, Map<String, Long> outputs) {
        var slots = new ArrayList<GraphRecipe.Slot<String>>();
        for (String input : inputs) slots.add(new GraphRecipe.Slot<>(input, 1L, slots.size()));
        recipes.put(id, new GraphRecipe<>(id, id, slots, outputs));
        steps.add(new PlanStep.Batch(id, RUNS));
        machines.put(id, new Provider(id, 1, LOT, n -> DURATION, 0));
    }

    private static void queue() {
        var random = new Random(180521);
        var waiting = new LinkedHashMap<Integer, Long>();
        var q = new JitFlowQueue();
        boolean bypassed = false;
        for (int step = 0; step < 20_000; step++) {
            if (waiting.isEmpty() || random.nextBoolean()) {
                int node = random.nextInt(128);
                long score = random.nextInt(4) == 0 ? 1L << random.nextInt(8) : 0;
                q.add(node, score);
                waiting.putIfAbsent(node, score);
            } else {
                boolean rank = random.nextBoolean();
                int oldest = waiting.keySet().iterator().next();
                int best = oldest;
                if (!bypassed && rank) for (var entry : waiting.entrySet())
                    if (entry.getValue() > waiting.get(best)) best = entry.getKey();
                check(q.peek(rank) == best && q.poll(rank) == best, "rank or FIFO turn");
                waiting.remove(best);
                bypassed = best != oldest;
            }
            check(q.isEmpty() == waiting.isEmpty() && q.fanOut() == (waiting.size() > 1), "queue size");
        }
    }

    private static void check(boolean success, String reason) {
        if (!success) throw new AssertionError(reason);
    }
}
