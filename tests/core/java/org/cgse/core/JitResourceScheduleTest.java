// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

import org.cgse.core.GraphJobRuntime.Backend;
import org.cgse.core.JitMachineSimulation.Machine;
import org.cgse.core.JitMachineSimulation.Provider;
import org.cgse.core.JitMachineSimulation.Result;

/**
 * Release independent branches together and consume one item from each at a final join.
 * Vary only the witness order, preserving the recipe table, join slots and provider assignments.
 * Check physical bounds, activation of the longest branch and mixed queue fairness.
 */
public final class JitResourceScheduleTest {
    private enum Order { FORWARD, REVERSE, SHUFFLED }
    private enum Layout { STOCK, WAVE, SHARED, MIXED }
    private static boolean profiles, historical;

    public static void main(String[] args) {
        profiles = List.of(args).contains("--profiles");
        historical = List.of(args).contains("--report-only");
        int samples = 0;
        long seed = 20261215L;
        for (String arg : args) {
            if (arg.startsWith("--sweep=")) {
                samples = Integer.parseInt(arg.substring(8));
                if (samples <= 0) throw new IllegalArgumentException(arg);
            } else if (arg.startsWith("--seed=")) seed = Long.parseLong(arg.substring(7));
        }
        if (samples > 0) {
            for (int i = 0; i < samples; i++) sweep(seed + i);
            System.out.println("JitResourceScheduleTest PASS");
            return;
        }
        compare("stock", Layout.STOCK, 32, 1, 1, 13, 2);
        compare("wake", Layout.WAVE, 32, 1, 1, 13, 2);
        compare("shared", Layout.SHARED, 16, 1, 4, 7, 2);
        compare("repeat", Layout.SHARED, 8, 12, 2, 4, 2);
        // A short branch with the slowest provider counters a depth-only policy.
        compare("shallow", Layout.WAVE, 16, 8, 1, 2, 37);
        // Track the first dispatch of a stock-funded branch during a wave of receipts.
        compare("mixed", Layout.MIXED, 64, 1, 1, 23, 2);
        compare("wide", Layout.WAVE, 256, 1, 2, 103, 2);
        if (List.of(args).contains("--large")) compare("large", Layout.WAVE, 2048, 1, 4, 211, 2);
        System.out.println("JitResourceScheduleTest PASS");
    }

    private static void compare(String name, Layout layout, int width, int runs, int budget, int deep, int shallow) {
        compare(name, layout, width, runs, budget, deep, shallow, 6, 731, false);
    }

    // Vary speed independently of depth. In particular, the short arm may
    // dominate the makespan and received work can compete with funded work.
    private static void sweep(long seed) {
        var rng = new java.util.SplittableRandom(seed);
        var layout = Layout.values()[Math.floorMod(seed, Layout.values().length)];
        int width = rng.nextInt(8, 89), runs = rng.nextInt(2, 13), budget = rng.nextInt(1, 9);
        int deep = rng.nextInt(1, 25), shallow = rng.nextInt(1, 65), length = rng.nextInt(3, 11);
        String label = "sweep_" + seed + "_" + layout + "_" + width + "x" + runs + "x" + budget +
                "_" + length + "x" + deep + "_" + shallow;
        compare(label, layout, width, runs, budget, deep, shallow, length, seed, true);
    }

    private static void compare(String name, Layout layout, int width, int runs, int budget, int deep, int shallow,
                                int length, long seed, boolean sweep) {
        boolean feed = layout != Layout.STOCK;
        boolean shared = layout == Layout.SHARED;
        var recipes = new LinkedHashMap<String, GraphRecipe<String>>();
        var providers = new LinkedHashMap<String, Provider>();
        var join = new ArrayList<GraphRecipe.Slot<String>>();
        var branches = new ArrayList<List<PlanStep>>();
        var initial = new LinkedHashMap<String, Long>();
        long units = (long) width * runs;
        if (feed) {
            recipes.put("source", new GraphRecipe<>("source", "source", List.of(new GraphRecipe.Slot<>("raw", 1)),
                    Map.of("feed", units)));
            providers.put("source", new Provider("source", layout == Layout.MIXED ? 1 : 3));
            initial.put("raw", 1L);
        } else initial.put("feed", units);
        var entry = new Provider("entry", 3);
        for (int i = 0; i < width; i++) {
            var branch = new ArrayList<PlanStep>();
            String input = "feed";
            int depth = i == 0 ? length : 1 + i % 2;
            for (int j = 0; j < depth; j++) {
                String id = "stage" + i + "_" + j;
                recipes.put(id, new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>(input, 1)), Map.of(id, 1L)));
                int delay = j == 0 ? 3 : i == 0 ? deep : i == 1 ? shallow : 2;
                providers.put(id, shared && j == 0 ? entry : new Provider(id, delay));
                branch.add(new PlanStep.Batch(id, runs));
                input = id;
            }
            branches.add(branch);
            join.add(new GraphRecipe.Slot<>(input, 1, i));
        }
        if (layout == Layout.MIXED) {
            initial.put("stock", (long) runs);
            recipes.put("side", new GraphRecipe<>("side", "side", List.of(new GraphRecipe.Slot<>("stock", 1)),
                    Map.of("side", 1L)));
            providers.put("side", new Provider("side", 2));
            join.add(new GraphRecipe.Slot<>("side", 1, width));
        }
        recipes.put("join", new GraphRecipe<>("join", "join", join, Map.of("out", 1L)));
        providers.put("join", new Provider("join", 2));
        // First unit traverses the whole path. Each later unit needs another
        // slot on its slowest machine. The last shared entry must also reach the join.
        long deepPath = 3 + (length - 1L) * deep + (runs - 1L) * Math.max(3, deep);
        long shortPath = 3 + shallow + (runs - 1L) * Math.max(3, shallow);
        long earliest = Math.max(Math.max(deepPath, shortPath), shared ? units * 3 : 0) + 2;
        for (var order : Order.values()) {
            var ordered = new ArrayList<>(branches);
            if (order == Order.REVERSE) Collections.reverse(ordered);
            if (order == Order.SHUFFLED) Collections.shuffle(ordered, new Random(seed));
            var steps = new ArrayList<PlanStep>();
            if (feed) steps.add(new PlanStep.Batch("source", 1));
            ordered.forEach(steps::addAll);
            if (layout == Layout.MIXED) steps.add(new PlanStep.Batch("side", runs));
            steps.add(new PlanStep.Batch("join", runs));
            var plan = new GraphPlan<>("out", runs, false, new PlanStep.Sequence(steps), recipes, initial,
                    Map.of(), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
            for (var backend : Backend.values()) {
                var result = new JitMachineSimulation(plan, backend, providers).run(budget, 20000, -1,
                        sweep, JitMachineSimulation.Costs.ZERO, sweep ? JitMachineSimulation.Pump.AFTER :
                                JitMachineSimulation.Pump.BEFORE, sweep ? 1 : 0);
                String label = "QUEUE case=" + name + " order=" + order + " backend=" + backend;
                verify(label, result, providers, runs, units, budget, earliest);
                var machines = result.machines();
                var deepStage = machines.get("stage0_1");
                int sideFirst = layout == Layout.MIXED ? machines.get("side").first() : -1;
                // One dispatch per logical tick. The side job is funded from the start.
                // Use the same half-wave starvation guard as JitWakeLatencyTest.
                if (!sweep && layout == Layout.MIXED && backend == Backend.JIT_GRAPH)
                    check(sideFirst < width / 2, label + " stock branch starved until " + sideFirst);
                if (!sweep && !historical && backend == Backend.JIT_GRAPH && feed) {
                    int started = machines.get("source").finish();
                    // The shared entry has one name for all branches. Its
                    // first downstream receipt identifies the winning arm.
                    if (shared) check(deepStage.first() == started + 3, label + " shared entry order");
                    else check(machines.get("stage0_0").first() == started, label + " long arm not released first");
                    if (shared && runs == 1)
                        check(machines.get("entry").idle() < units, label + " idle between shared grants");
                }
                if (profiles && backend == Backend.JIT_GRAPH && runs > 1) {
                    for (var pump : JitMachineSimulation.Pump.values()) {
                        int delay = pump == JitMachineSimulation.Pump.AFTER ? 1 : 0;
                        var sample = new JitMachineSimulation(plan, backend, providers)
                                .run(budget, 20000, -1, true, JitMachineSimulation.Costs.ZERO, pump, delay);
                        verify(label, sample, providers, runs, units, budget, earliest);
                        check(pump == JitMachineSimulation.Pump.OFF ? sample.workerTasks() == 0 :
                                sample.templates().installed() > 0 && sample.templates().applied() > 0, label + " forecast");
                        System.out.printf("POLICY case=%s order=%s pump=%s delay=%d ticks=%d probes=%d tasks=%d%n",
                                name, order, pump, delay, sample.ticks(), sample.probes(), sample.workerTasks());
                    }
                }
                System.out.printf("%s ticks=%d checks=%d probes=%d pushes=%d first=%d idle=%d poolIdle=%d " +
                                "join=%d shallowFirst=%d sideFirst=%d%n", label, result.ticks(), result.checks(),
                        machines.values().stream().mapToInt(Machine::probes).sum(), result.dispatches(), deepStage.first(),
                        deepStage.idle(), shared ? machines.get("entry").idle() : 0, machines.get("join").first(),
                        machines.get("stage1_1").first(), sideFirst);
            }
        }
    }

    private static void verify(String label, Result result, Map<String, Provider> providers,
                               int runs, long units, int budget, long earliest) {
        var machines = result.machines();
        boolean feed = providers.containsKey("source");
        int release = feed ? machines.get("source").finish() : 0;
        long pushes = (long) (providers.size() - (feed ? 1 : 0)) * runs + (feed ? 1 : 0);
        check(result.refunds().isEmpty() && result.dispatches() == pushes, label + " physical bill");
        check(result.ticks() >= (pushes - 1) / budget + 2, label + " dispatch bandwidth");
        var join = machines.get("join");
        check(join.finish() >= release + earliest, label + " impossible chain time");
        check(result.ticks() >= join.finish(), label + " settlement before receipt");
        for (var provider : providers.values()) {
            String name = provider.name();
            var m = machines.get(name);
            long count = name.equals("source") ? 1 : name.equals("entry") ? units : runs;
            int delay = provider.duration().applyAsInt(1);
            check(m.first() >= 0 && m.peak() == 1 && m.idle() >= 0 && m.pushes() == count && m.busy() == count * delay,
                    label + " workload " + name);
            if (name.equals("source") || name.equals("join")) continue;
            if (!name.equals("side")) check(m.first() >= release, label + " premature launch " + name);
            check(join.first() >= m.first() + delay && join.finish() >= m.finish() + 2,
                    label + " premature join " + name);
        }
    }

    private static void check(boolean ok, String reason) {
        if (!ok) throw new AssertionError(reason);
    }
}
