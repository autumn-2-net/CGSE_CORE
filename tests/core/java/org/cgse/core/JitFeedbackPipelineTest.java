// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.cgse.core.GraphJobRuntime.Backend;
import org.cgse.core.JitMachineSimulation.Provider;

/** Saturated token rings. A return at tick t can fund the next stage at t. */
public final class JitFeedbackPipelineTest {
    private static final int RUNS = 32, DELAY = 20, BUDGET = 64;
    private enum Input { NONE, CIRCUIT, VIRTUAL, MIXED, REMAINDER }
    private enum Order { RING, RING_FIRST, DAG_FIRST }

    public static void main(String[] args) {
        var misses = new ArrayList<String>();
        for (int width : new int[] {3, 4, 8, 65}) {
            for (Input input : Input.values()) {
                run(width, input, Order.RING, -1, misses);
                run(width, input, Order.RING, 37, misses);
            }
        }
        run(4, Input.NONE, Order.RING_FIRST, -1, misses);
        run(4, Input.NONE, Order.DAG_FIRST, -1, misses);
        if (!misses.isEmpty()) {
            if (!List.of(args).contains("--report-only")) throw new AssertionError(misses);
            System.out.println("JitFeedbackPipelineTest timing violations " + misses);
        } else System.out.println("JitFeedbackPipelineTest PASS");
    }

    private static void run(int width, Input input, Order order, int restoreAt, List<String> misses) {
        String name = "w" + width + "_" + input + "_" + order + (restoreAt < 0 ? "" : "_restore");
        var recipes = new LinkedHashMap<String, GraphRecipe<String>>();
        var initial = new LinkedHashMap<String, Long>();
        var seeds = Map.of("k0", (long) width);
        initial.putAll(seeds);
        var refunds = new LinkedHashMap<>(seeds);
        if (input == Input.REMAINDER) {
            initial.put("k1", 1L);
            refunds.put("k1", 1L);
        }
        var word = new ArrayList<PlanStep>();
        for (int i = 0; i < width; i++) {
            String id = "r" + i;
            var slots = new ArrayList<GraphRecipe.Slot<String>>();
            slots.add(new GraphRecipe.Slot<>("k" + i, input == Input.REMAINDER && i == 1 ? 2 : 1, 0));
            var outputs = new LinkedHashMap<String, Long>();
            outputs.put("k" + (i + 1) % width, input == Input.REMAINDER && i == 0 ? 2L : 1L);
            if (i == width - 1) outputs.put("out", 1L);
            if (input == Input.CIRCUIT && i == 0) {
                slots.add(new GraphRecipe.Slot<>("circuit", 1, 1, true));
                initial.put("circuit", (long) RUNS);
            } else if (input == Input.VIRTUAL) {
                slots.add(new GraphRecipe.Slot<>("token", 1, 1, true, true));
                initial.put("token", 1L);
                outputs.put("token", 1L);
                refunds.put("token", 1L);
            }
            recipes.put(id, new GraphRecipe<>(id, id, slots, outputs));
            word.add(new PlanStep.Batch(id, 1));
        }
        PlanStep ring = new PlanStep.Repeat(new PlanStep.Sequence(word), RUNS);
        PlanStep steps = ring;
        if (order != Order.RING) {
            // Both components feed the final sink. Neither can supply the other.
            initial.put("raw", (long) RUNS);
            recipes.put("a", new GraphRecipe<>("a", "a", List.of(new GraphRecipe.Slot<>("raw", 1)), Map.of("part", 1L)));
            recipes.put("b", new GraphRecipe<>("b", "b", List.of(new GraphRecipe.Slot<>("part", 1)), Map.of("out", 1L)));
            var line = new PlanStep.Sequence(List.of(new PlanStep.Batch("a", RUNS), new PlanStep.Batch("b", RUNS)));
            steps = new PlanStep.Sequence(order == Order.DAG_FIRST ? List.of(line, ring) : List.of(ring, line));
        }
        var plan = new GraphPlan<>("out", order == Order.RING ? RUNS : 2 * RUNS, true, steps, recipes, initial,
                seeds, Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
        var providers = new LinkedHashMap<String, Provider>();
        for (String id : recipes.keySet()) providers.put(id, new Provider(id, DELAY));
        boolean mixed = input == Input.MIXED;
        if (mixed) providers.put("r0", new Provider("r0", 0));
        int delayed = mixed ? width - 1 : width;
        int ideal = (delayed + RUNS - 1) * DELAY;
        for (Backend backend : Backend.values()) {
            var result = new JitMachineSimulation(plan, backend, providers).run(BUDGET, 100000, restoreAt);
            check(result.refunds().equals(refunds), name + " seed or configuration balance");
            check(result.dispatches() == recipes.size() * RUNS && result.ticks() >= ideal, name + " physical bound");
            long idle = 0;
            for (var entry : result.machines().entrySet()) {
                var m = entry.getValue();
                boolean instant = mixed && entry.getKey().equals("r0");
                check(m.peak() == 1 && m.pushes() == RUNS && m.busy() == (instant ? 0 : RUNS * DELAY), name + " machine load");
                if (!instant) idle += m.idle();
            }
            int first = result.machines().get("r0").first();
            int tail = result.machines().get("r" + (width - 1)).first();
            int dagFirst = order == Order.RING ? -1 : result.machines().get("a").first();
            int dagFinish = order == Order.RING ? -1 : result.machines().get("b").finish();
            System.out.printf("RING case=%s backend=%s width=%d ticks=%d ideal=%d checks=%d pushes=%d " +
                            "peak=%d first=%d tail=%d idle=%d dagFirst=%d dagFinish=%d%n",
                    name, backend, width, result.ticks(), ideal, result.checks(), result.dispatches(),
                    result.peakFlights(), first, tail, idle, dagFirst, dagFinish);
            if (backend == Backend.JIT_GRAPH && (result.ticks() != ideal || first != 0 || idle != 0 ||
                    tail != (delayed - 1) * DELAY || order != Order.RING && (dagFirst != 0 || dagFinish != (RUNS + 1) * DELAY)))
                misses.add(name);
        }
    }

    private static void check(boolean ok, String message) { if (!ok) throw new AssertionError(message); }
}
