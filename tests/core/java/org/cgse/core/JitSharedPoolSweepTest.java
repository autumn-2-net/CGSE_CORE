// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;

import org.cgse.core.GraphJobRuntime.Backend;
import org.cgse.core.JitMachineSimulation.Dispatch;
import org.cgse.core.JitMachineSimulation.Provider;
import org.cgse.core.JitMachineSimulation.Pump;

/**
 * Run nine paired orders per seed. --seed=20261215 --seeds=12 covers 108 pairs.
 * --large increases both width and demand. Replay one row with --case=S20261215_CROSS_STAGE
 * and optionally --trace. Timing differences are measurements, never permission to lose work.
 */
public final class JitSharedPoolSweepTest {
    private enum Layout { CROSS, REVISIT, FORK }
    private enum Order { STAGE, REVERSE, SHUFFLE }

    public static void main(String[] args) {
        if (args.length == 0) slotOrder();
        long first = 20261215L;
        int seeds = 1;
        boolean large = false, trace = false;
        String filter = null;
        for (String arg : args) {
            if (arg.equals("--large")) large = true;
            else if (arg.equals("--trace")) trace = true;
            else if (arg.startsWith("--seed=")) first = Long.parseLong(arg.substring(7));
            else if (arg.startsWith("--seeds=")) seeds = Integer.parseInt(arg.substring(8));
            else if (arg.startsWith("--case=")) filter = arg.substring(7);
            else throw new IllegalArgumentException(arg);
        }
        if (filter != null) {
            if (!filter.startsWith("S") || !filter.contains("_")) throw new IllegalArgumentException(filter);
            first = Long.parseLong(filter.substring(1, filter.indexOf('_')));
            large = filter.endsWith("_large");
            seeds = 1;
        }
        int pairs = 0;
        for (int i = 0; i < seeds; i++) for (var layout : Layout.values()) {
            long seed = first + i;
            var network = new JitSharedPoolSweepTest(seed, layout, large);
            for (var order : Order.values()) {
                String name = "S" + seed + "_" + layout + "_" + order + (large ? "_large" : "");
                if (filter != null && !filter.equals(name)) continue;
                var plan = network.plan(order);
                for (var backend : Backend.values()) network.run(name, plan, backend, trace);
                pairs++;
            }
        }
        check(pairs > 0, "No matching pool cases");
        System.out.println("JitSharedPoolSweepTest PASS");
    }

    private final long seed;
    private final Layout layout;
    private final SplittableRandom random;
    private final int lanes, runs, budget, restore, workerDelay;
    private final int[] slots;
    private final List<List<String>> routes = new ArrayList<>();
    private final Map<String, GraphRecipe<String>> recipes = new LinkedHashMap<>();
    private final Map<String, Provider> providers = new LinkedHashMap<>();

    private JitSharedPoolSweepTest(long seed, Layout layout, boolean large) {
        this.seed = seed;
        this.layout = layout;
        random = new SplittableRandom(seed + 1009L * layout.ordinal());
        lanes = large ? random.nextInt(32, 49) : random.nextInt(5, 9);
        runs = large ? random.nextInt(20, 33) : random.nextInt(6, 12);
        budget = 1 << random.nextInt(4);
        restore = (seed + layout.ordinal()) % 2 == 0 ? 2 : -1;
        workerDelay = random.nextInt(4);
        slots = new int[layout.ordinal() + 2];
        slots[0] = 1;
        slots[1] = random.nextInt(2, 4);
        for (int p = 2; p < slots.length; p++) slots[p] = random.nextInt(1, 4);

        // CROSS visits A then B or B then A. REVISIT returns to the entry pool.
        // FORK releases a wave of unequal branches and rejoins them on the source pool.
        if (layout == Layout.FORK) {
            var products = new LinkedHashMap<String, Long>();
            for (int i = 0; i < lanes; i++) products.put("feed" + i, 1L);
            add("split", 0, List.of("raw"), products);
        }
        var join = new ArrayList<String>();
        for (int lane = 0; lane < lanes; lane++) {
            int depth = switch (layout) {
                case CROSS -> 2;
                case REVISIT -> 4;
                case FORK -> random.nextInt(2, 6);
            };
            var route = new ArrayList<String>();
            String input = layout == Layout.FORK ? "feed" + lane : "raw";
            for (int stage = 0; stage < depth; stage++) {
                String id = "r" + lane + "_" + stage;
                String output = layout == Layout.REVISIT && stage + 1 == depth ? "out" : id;
                int pool = (lane + stage) % slots.length;
                add(id, pool, List.of(input), Map.of(output, 1L));
                route.add(id);
                input = output;
            }
            routes.add(route);
            join.add(input);
        }
        if (layout != Layout.REVISIT) add("join", 0, join, Map.of("out", 1L));
    }

    private void add(String id, int pool, List<String> inputs, Map<String, Long> outputs) {
        var ports = new ArrayList<GraphRecipe.Slot<String>>();
        for (var input : inputs) ports.add(new GraphRecipe.Slot<>(input, 1, ports.size()));
        recipes.put(id, new GraphRecipe<>(id, id, ports, outputs));
        int batch = random.nextInt(1, 5);
        int delay = random.nextInt(3, 27), phase = random.nextInt(4);
        // The ordinal belongs to the physical pool. Replaying a different witness
        // sees the same service rule even when another recipe claims that ordinal.
        providers.put(id, new Provider("p" + pool, slots[pool], batch,
                n -> layout == Layout.REVISIT && n % 4 == phase ? 3 : delay, 0));
    }

    private GraphPlan<String> plan(Order order) {
        // Only the serial encoding changes across this triple. Keep the binding table,
        // physical routes, initial stock, branch lengths and join slot order fixed.
        var word = new ArrayList<PlanStep>();
        if (layout == Layout.FORK) word.add(new PlanStep.Batch("split", runs));
        switch (order) {
            case STAGE -> {
                int depth = routes.stream().mapToInt(List::size).max().orElseThrow();
                for (int d = 0; d < depth; d++) for (var route : routes)
                    if (route.size() > d) word.add(new PlanStep.Batch(route.get(d), runs));
            }
            case REVERSE -> {
                for (int i = lanes - 1; i >= 0; i--) for (var id : routes.get(i))
                    word.add(new PlanStep.Batch(id, runs));
            }
            case SHUFFLE -> {
                var permutation = new SplittableRandom(seed);
                var open = new ArrayList<Integer>();
                for (int i = 0; i < lanes; i++) open.add(i);
                int[] next = new int[lanes];
                while (!open.isEmpty()) {
                    int position = permutation.nextInt(open.size()), lane = open.get(position);
                    var route = routes.get(lane);
                    word.add(new PlanStep.Batch(route.get(next[lane]++), runs));
                    if (next[lane] == route.size()) open.remove(position);
                }
            }
        }
        if (layout != Layout.REVISIT) word.add(new PlanStep.Batch("join", runs));
        long total = (long) lanes * runs;
        return new GraphPlan<>("out", layout == Layout.REVISIT ? total : runs, false,
                new PlanStep.Sequence(word), recipes, Map.of("raw", layout == Layout.FORK ? (long) runs : total),
                Map.of(), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
    }

    private static void slotOrder() {
        // The return and the retry alarm contend for p0 at tick 234.
        var cross = new JitSharedPoolSweepTest(20261250, Layout.CROSS, false);
        var result = cross.checkJoin(Order.SHUFFLE, 356, List.of(3L, 3L));
        long idle = result.machines().values().stream().mapToLong(JitMachineSimulation.Machine::idle).sum();
        check(result.probes() <= 165 && idle <= 377, "extra probing or idle time at the shared slot");

        // A premature upstream push would split its last two runs and take 415 ticks.
        for (var order : Order.values()) {
            new JitSharedPoolSweepTest(935465, Layout.FORK, false)
                    .checkJoin(order, 398, List.of(1L, 1L, 1L, 1L, 1L, 1L));
        }
        // A one-push budget exposes another split after the earlier release won.
        new JitSharedPoolSweepTest(20273052, Layout.CROSS, false)
                .checkJoin(Order.SHUFFLE, 414, List.of(1L, 2L, 2L, 2L));
    }

    private JitMachineSimulation.Result checkJoin(Order order, int ticks, List<Long> expected) {
        var host = new JitMachineSimulation(plan(order), Backend.JIT_GRAPH, providers);
        var log = host.traceDispatches();
        var result = simulate(host);
        var lots = log.stream().filter(d -> d.recipe().equals("join")).map(Dispatch::runs).sorted().toList();
        check(result.refunds().isEmpty() && result.ticks() <= ticks && lots.equals(expected),
                "S" + seed + "_" + layout + "_" + order + " ticks=" + result.ticks() + " join=" + lots);
        return result;
    }

    private JitMachineSimulation.Result simulate(JitMachineSimulation host) {
        return host.run(budget, 100 + 40 * recipes.size() * runs, restore, true,
                JitMachineSimulation.Costs.ZERO, Pump.AFTER, workerDelay);
    }

    private void run(String name, GraphPlan<String> plan, Backend backend, boolean trace) {
        var host = new JitMachineSimulation(plan, backend, providers);
        var log = host.traceDispatches();
        var r = simulate(host);
        String label = "case=" + name + " backend=" + backend;
        check(r.refunds().isEmpty() && r.dispatches() == log.size() && r.machines().size() == slots.length,
                label + " settlement");
        int totalSlots = 0, overlaps = 0, overtakes = 0;
        long busy = 0, idle = 0, probes = 0, lower = 0;
        for (int p = 0; p < slots.length; p++) {
            String pool = "p" + p;
            var machine = r.machines().get(pool);
            var active = new ArrayList<Dispatch>();
            int pushes = 0, peak = 0;
            long load = 0;
            for (var d : log) {
                var route = providers.get(d.recipe());
                if (!route.name().equals(pool)) continue;
                pushes++;
                check(d.runs() <= route.maxBatch() && d.duration() == route.duration().applyAsInt(pushes),
                        label + " invalid route");
                active.removeIf(old -> old.tick() + old.duration() <= d.tick());
                for (var old : active) if (!old.recipe().equals(d.recipe())) {
                    overlaps++;
                    if (old.tick() + old.duration() > d.tick() + d.duration()) overtakes++;
                }
                active.add(d);
                peak = Math.max(peak, active.size());
                load += d.duration();
            }
            long span = (long) (machine.finish() - machine.first()) * slots[p];
            check(peak <= slots[p] && peak == machine.peak() && pushes == machine.pushes() &&
                    load == machine.busy() && span - load == machine.idle() && machine.finish() <= r.ticks(),
                    label + " invalid occupancy " + pool);
            lower = Math.max(lower, (load + slots[p] - 1) / slots[p]);
            totalSlots += slots[p];
            busy += load;
            idle += machine.idle();
            probes += machine.probes();
        }
        check(probes == r.probes() && probes >= r.dispatches() && r.peakFlights() <= totalSlots &&
                r.ticks() >= lower && r.partialGrants() > 0, label + " service bounds");
        System.out.printf("POOLS %s ticks=%d pools=%d pushes=%d probes=%d busy=%d idle=%d peak=%d " +
                        "nodes=%d lanes=%d runs=%d budget=%d slots=%d restore=%d workerDelay=%d checks=%d " +
                        "partial=%d reordered=%d overlap=%d overtakes=%d lower=%d workerTasks=%d%n",
                label, r.ticks(), slots.length, r.dispatches(), probes, busy, idle, r.peakFlights(),
                recipes.size(), lanes, runs, budget, totalSlots, restore, workerDelay, r.checks(),
                r.partialGrants(), r.reordered(), overlaps, overtakes, lower, r.workerTasks());
        if (trace) for (var d : log)
            System.out.printf("PUSH %s tick=%d pool=%s recipe=%s runs=%d duration=%d%n", label, d.tick(),
                    providers.get(d.recipe()).name(), d.recipe(), d.runs(), d.duration());
    }

    private static void check(boolean ok, String message) { if (!ok) throw new AssertionError(message); }
}
