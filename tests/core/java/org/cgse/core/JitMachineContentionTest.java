// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.cgse.core.GraphJobRuntime.Backend;
import org.cgse.core.JitMachineSimulation.Dispatch;
import org.cgse.core.JitMachineSimulation.Provider;
import org.cgse.core.JitMachineSimulation.Pump;

/** Physical slots are shared across bindings. The runtime sees only individual grants and receipts. */
public final class JitMachineContentionTest {
    private static final int LANES = 8, RUNS = 19, BUDGET = 12;
    private enum Layout { COMMON_OUTPUT, CROSS_JOIN }

    public static void main(String[] args) {
        for (var layout : Layout.values()) {
            var flat = new JitMachineContentionTest(layout, false);
            var repeated = new JitMachineContentionTest(layout, true);
            for (int restore : new int[]{-1, 2, 37}) {
                int flatTicks = flat.compare(restore);
                int repeatedTicks = repeated.compare(restore);
                check(flatTicks == repeatedTicks, layout + " repeat changed makespan at reload " + restore);
            }
        }
        System.out.println("JitMachineContentionTest PASS");
    }

    private final Map<String, GraphRecipe<String>> recipes = new LinkedHashMap<>();
    private final Map<String, Provider> providers = new LinkedHashMap<>();
    private final List<PlanStep> word = new ArrayList<>();
    private final Layout layout;
    private final boolean repeat;
    private final GraphPlan<String> plan;

    private JitMachineContentionTest(Layout layout, boolean repeat) {
        this.layout = layout;
        this.repeat = repeat;
        var initial = new LinkedHashMap<String, Long>();
        var join = new ArrayList<GraphRecipe.Slot<String>>();
        for (int i = 0; i < LANES; i++) {
            // In the crossing layout half the lines need A then B, the other half B then A.
            boolean cross = layout == Layout.CROSS_JOIN;
            boolean a = !cross || i < LANES / 2;
            initial.put("raw" + i, (long) RUNS);
            add("start" + i, List.of(new GraphRecipe.Slot<>("raw" + i, 1)), cross ? "mid" + i : "out",
                    a, 1 + i % 3, i % 2 == 0 ? 29 : 4);
            if (cross) {
                add("finish" + i, List.of(new GraphRecipe.Slot<>("mid" + i, 1)), "part" + i,
                        !a, 1 + (i + 1) % 3, i % 2 == 0 ? 7 : 16);
                join.add(new GraphRecipe.Slot<>("part" + i, 1));
            }
        }
        if (!join.isEmpty()) add("join", join, "out", true, 2, 11);
        PlanStep steps = new PlanStep.Sequence(word);
        if (repeat) steps = new PlanStep.Repeat(steps, RUNS);
        plan = new GraphPlan<>("out", join.isEmpty() ? RUNS * LANES : RUNS, false, steps,
                recipes, initial, Map.of(), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
    }

    private void add(String id, List<GraphRecipe.Slot<String>> slots, String output, boolean a, int limit, int delay) {
        recipes.put(id, new GraphRecipe<>(id, id, slots, Map.of(output, 1L)));
        word.add(new PlanStep.Batch(id, repeat ? 1 : RUNS));
        providers.put(id, new Provider(a ? "A" : "B", a ? 2 : 3, limit, n -> delay, 0));
    }

    private int compare(int restore) {
        int graph = run(Backend.GRAPH, restore);
        int jit = run(Backend.JIT_GRAPH, restore);
        check(jit <= graph, layout + " slower than Graph under shared load " + jit + " > " + graph);
        return jit;
    }

    private int run(Backend backend, int restore) {
        var host = new JitMachineSimulation(plan, backend, providers);
        var trace = host.traceDispatches();
        var result = host.run(BUDGET, 20000, restore, true, JitMachineSimulation.Costs.ZERO, Pump.AFTER, 2);
        String scenario = layout + (repeat ? "_repeat" : "_flat") + "_restore" + restore;
        String name = scenario + " backend=" + backend;
        check(result.refunds().isEmpty() && result.dispatches() == trace.size() &&
                result.receipts() == trace.size(), name + " physical transfers");
        check(result.machines().size() == (layout == Layout.COMMON_OUTPUT ? 1 : 2), name + " pool count");
        int outstanding = 0;
        int allOverlaps = 0, allOvertakes = 0;
        long totalBusy = 0, totalIdle = 0;
        for (var entry : result.machines().entrySet()) {
            String pool = entry.getKey();
            var machine = entry.getValue();
            int slots = pool.equals("A") ? 2 : 3;
            int peak = 0, overlaps = 0, overtakes = 0, pushes = 0;
            long busy = 0;
            var active = new ArrayList<Dispatch>();
            // Reconstruct each interval independently of the simulator's slot counters.
            for (var d : trace) {
                var provider = providers.get(d.recipe());
                if (!provider.name().equals(pool)) continue;
                pushes++;
                check(d.runs() <= provider.maxBatch() && d.duration() == provider.duration().applyAsInt(pushes),
                        name + " wrong route " + d);
                active.removeIf(old -> old.tick() + old.duration() <= d.tick());
                for (var old : active) if (!old.recipe().equals(d.recipe())) {
                    overlaps++;
                    if (d.tick() + d.duration() < old.tick() + old.duration()) overtakes++;
                }
                active.add(d);
                peak = Math.max(peak, active.size());
                if (d.tick() < restore && d.tick() + d.duration() > restore) outstanding++;
                busy += d.duration();
            }
            check(peak <= slots && peak == machine.peak() && pushes == machine.pushes() &&
                    busy == machine.busy() && busy <= (long) slots * result.ticks(), name + " load " + machine);
            totalBusy += busy;
            totalIdle += machine.idle();
            allOverlaps += overlaps;
            allOvertakes += overtakes;
            System.out.printf("POOL case=%s pool=%s ticks=%d pushes=%d probes=%d peak=%d busy=%d " +
                            "idle=%d overlap=%d overtakes=%d partial=%d reordered=%d%n",
                    name, pool, result.ticks(), pushes, machine.probes(), peak, busy, machine.idle(),
                    overlaps, overtakes, result.partialGrants(), result.reordered());
            if (backend == Backend.JIT_GRAPH) {
                check(peak == slots && machine.probes() > pushes, name + " no contention on " + pool);
                check(overlaps > 0 && overtakes > 0, name + " no cross-recipe overtaking on " + pool);
            }
        }
        if (backend == Backend.JIT_GRAPH) {
            check(result.partialGrants() > 0 && result.reordered() > 0, name + " missing partial or late grant");
            if (restore >= 0) check(outstanding >= 2, name + " concurrent flights at reload " + outstanding);
        }
        // One makespan per order even when two pools are busy simultaneously.
        System.out.printf("CONTENTION case=%s pools=%d ticks=%d pushes=%d probes=%d peak=%d busy=%d " +
                        "idle=%d overlap=%d overtakes=%d partial=%d reordered=%d%n",
                name, result.machines().size(), result.ticks(), result.dispatches(), result.probes(),
                result.peakFlights(), totalBusy, totalIdle, allOverlaps, allOvertakes, result.partialGrants(),
                result.reordered());
        return result.ticks();
    }

    private static void check(boolean ok, String detail) {
        if (!ok) throw new AssertionError(detail);
    }
}
