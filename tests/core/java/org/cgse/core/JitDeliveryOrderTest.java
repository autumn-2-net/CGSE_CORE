// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.cgse.core.JitMachineSimulation.*;

/** One replenishing fork, competing heads, independent postprocessing. */
public final class JitDeliveryOrderTest {
    public static void main(String[] args) {
        distinctProviders();
        competingPools();
        probeAndRelease();
        for (boolean tool : List.of(false, true)) for (int reload : new int[] {-1, 407}) {
            for (var order : List.of(List.of(1, 4, 12, 40), List.of(40, 12, 4, 1))) {
                simulate(tool, reload, order, false);
                simulate(tool, reload, order, true);
            }
        }
    }

    private static void simulate(boolean tool, int reload, List<Integer> order, boolean split) {
        var recipes = new LinkedHashMap<String, GraphRecipe<String>>();
        var providers = new LinkedHashMap<String, Provider>();
        var inputs = new ArrayList<GraphRecipe.Slot<String>>();
        var sequence = new ArrayList<PlanStep>();
        for (int duration : order) {
            String a = "start" + duration, b = "finish" + duration;
            var start = new ArrayList<GraphRecipe.Slot<String>>();
            start.add(new GraphRecipe.Slot<>("feed", 1));
            if (tool) start.add(new GraphRecipe.Slot<>("tool", 1, 1, true, true));
            recipes.put(a, new GraphRecipe<>(a, a, start, tool ? Map.of("tool", 1L, a, 1L) : Map.of(a, 1L)));
            String pool = split && inputs.size() % 2 == 1 ? "parallel" : "shared";
            providers.put(a, new Provider(pool, 10));
            recipes.put(b, new GraphRecipe<>(b, b, List.of(new GraphRecipe.Slot<>(a, 1)), Map.of(b, 1L)));
            providers.put(b, new Provider(b, duration));
            inputs.add(new GraphRecipe.Slot<>(b, 1));
            sequence.add(new PlanStep.Batch(a, 1));
            sequence.add(new PlanStep.Batch(b, 1));
        }
        recipes.put("join", new GraphRecipe<>("join", "join", inputs, Map.of("result", 1L, "feed", 4L)));
        providers.put("join", new Provider("join", 2));
        sequence.add(new PlanStep.Batch("join", 1));
        var witness = new PlanStep.Repeat(new PlanStep.Sequence(sequence), 32);
        var stock = tool ? Map.of("feed", 4L, "tool", 1L) : Map.of("feed", 4L);
        var plan = new GraphPlan<>("result", 32, false, witness, recipes, stock,
                Map.of(), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
        PlanVerifier.verify(plan);
        var host = new JitMachineSimulation(plan, GraphJobRuntime.Backend.JIT_GRAPH, providers);
        var result = host.run(16, 4000, reload, true, Costs.ZERO);
        if (!result.refunds().equals(stock) || result.dispatches() != 9 * 32)
            throw new AssertionError("inventory or work changed");
        // The 40-tick tail, its head and the join take at least 52 ticks
        // per turn. Allow each learning window to miss the first three
        // head opportunities, and one additional split turn on reload.
        int optimum = 32 * (40 + 10 + 2);
        int learning = (reload < 0 ? 1 : 3) * 3 * 10;
        // Two distinct head pools need a replenishment interval and a
        // wave for subscribers already queued before the observation.
        if (split) learning += (reload < 0 ? 1 : 2) * 2 * 3 * 10;
        if (result.ticks() < optimum || result.ticks() > optimum + learning)
            throw new AssertionError(order + " completed at " + result.ticks() + ", restore " + reload);
    }

    private static void distinctProviders() {
        var fork = new JitPoolTiming.Fork();
        var longLeg = new JitPoolTiming.Leg<>("a", fork);
        var direct = new JitPoolTiming.Leg<>("c", fork);
        var clock = new JitPoolTiming<String>();
        clock.deliveries(Map.of("a", longLeg, "b", longLeg, "c", direct), Map.of());
        var input = List.of(new GraphRecipe.Slot<>("feed", 1));
        var a = new GraphRecipe<>("a", "a", input, Map.of("a", 1L));
        var c = new GraphRecipe<>("c", "c", input, Map.of("c", 1L));
        var pool = new String("p");
        clock.tick(1, true);
        clock.confirmed(Map.of("a", 1L), Map.of());
        clock.advanceIdle(10, 9);
        clock.confirmed(Map.of("b", 1L), Map.of());
        clock.bound(a.dispatch(), pool, false);
        clock.bound(c.dispatch(), new String("p"), true);
        if (clock.delivery(a) != 0) throw new AssertionError("token equality instead of identity");
        clock.bound(a.dispatch(), pool, false);
        clock.bound(c.dispatch(), pool, false);
        if (clock.delivery(a) != 0) throw new AssertionError("no busy probe");
        clock.bound(c.dispatch(), pool, true);
        if (clock.delivery(a) != 9 || clock.delivery(c) != 1) throw new AssertionError("lost delivery time");
        clock.advanceIdle(11, 1);
        clock.confirmed(Map.of("a", 1L), Map.of());
        clock.advanceIdle(12, 1);
        clock.confirmed(Map.of("b", 1L), Map.of());
        clock.advanceIdle(13, 1);
        clock.confirmed(Map.of("b", 1L), Map.of());
        if (clock.delivery(a) != 8) throw new AssertionError("smoothed twice after a single return");
        clock.bound(c.dispatch(), new Object(), true);
        if (clock.delivery(a) != 0) throw new AssertionError("stale provider");
        clock.tick(14, false);
        if (!fork.slots.isEmpty() || longLeg.cost != 0) throw new AssertionError("stale observation");
    }

    private static void competingPools() {
        var fork = new JitPoolTiming.Fork();
        var longLeg = new JitPoolTiming.Leg<>("a", fork);
        var c = new JitPoolTiming.Leg<>("c", fork);
        var d = new JitPoolTiming.Leg<>("d", fork);
        var clock = new JitPoolTiming<String>();
        clock.deliveries(Map.of("a", longLeg, "b", longLeg, "c", c, "d", d), Map.of("feed", fork));
        var input = List.of(new GraphRecipe.Slot<>("feed", 1));
        var a = new GraphRecipe<>("a", "a", input, Map.of("a", 1L));
        Object busy = new Object();
        clock.tick(1, true);
        longLeg.bind(busy, false);
        c.bind(busy, true);
        d.bind(new Object(), false);
        clock.confirmed(Map.of("a", 1L), Map.of());
        clock.advanceIdle(10, 9);
        clock.confirmed(Map.of("b", 1L, "feed", 1L), Map.of());
        if (clock.delivery(a) != 0) throw new AssertionError("no reference interval");
        clock.advanceIdle(20, 10);
        clock.confirmed(Map.of("feed", 1L), Map.of());
        if (clock.delivery(a) != 9 || d.competing()) throw new AssertionError("unrelated pool");
        // A slow transition must not pollute the ordinary estimate.
        clock.advanceIdle(120, 100);
        clock.confirmed(Map.of("feed", 1L), Map.of());
        clock.advanceIdle(140, 20);
        clock.confirmed(Map.of("feed", 1L), Map.of());
        if (clock.delivery(a) != 0) throw new AssertionError("slower wave still preferred");
        d.bind(null, false);
        d.bind(null, false);
        if (fork.slots.size() != 1) throw new AssertionError("stale membership");
        for (int i = 0; i < 100; i++) d.bind(new Object(), true);
        if (fork.slots.size() != 2) throw new AssertionError("retained old provider");
        d.bind(busy, true);
        if (clock.delivery(a) != 9) throw new AssertionError("lost single-pool timing");
        clock.tick(141, false);
        if (!fork.slots.isEmpty() || longLeg.cost != 0) throw new AssertionError("stale pool");
    }

    private static void probeAndRelease() {
        var retry = new JitRetryQueue();
        Object pool = new Object();
        retry.schedule(1, 0, 5, 0, pool, 1, true);
        retry.schedule(2, 0, 5, 0, pool, 40, true);
        retry.schedule(3, 0, 5, 0, pool, 9, true);
        if (retry.due(5) != 1) throw new AssertionError("probe failed to rotate");
        retry.schedule(1, 5, 10, 0, pool, 1, true);
        if (retry.poolReturned(8, pool) != 2) throw new AssertionError("probe displaced the longest leg");
    }
}
