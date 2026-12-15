// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.SplittableRandom;

import org.cgse.core.GraphJobRuntime.Backend;
import org.cgse.core.JitMachineSimulation.Costs;
import org.cgse.core.JitMachineSimulation.Provider;
import org.cgse.core.JitMachineSimulation.Pump;
import org.cgse.core.JitMachineSimulation.Result;

/**
 * Deterministic physical workloads. --large covers fixed extremes, --stress
 * generates thousand-stage networks. Use --case=NAME to replay a row,
 * or --report-only for historical timing.
 * --network=parallel,8,4,16 specifies shape (line, parallel, fork_join), lanes, depth and runs.
 * --delay=N overrides machine durations in ticks. --budget=N limits pushes per tick.
 * --events skips proven idle spans. --compare-clock also runs the full tick loop and
 * requires equality, so use short fixtures or --pump=off for time-sliced wide templates.
 * --costs=tick,check,probe,dispatch,receipt,worker supplies six synthetic ns prices.
 * --pump=before|after|off, --workers=N and --worker-delay=N schedule logical worker slots.
 * Every mode requires exact physical accounting and a completed order.
 */
public final class JitScaleTest {
    private enum Shape { LINE, PARALLEL, FORK_JOIN }
    private enum Config { NONE, CIRCUIT, VIRTUAL }
    private enum Timing { EVEN, JITTER, PARTIAL, BLOCKED }
    private static final int BUDGET = 32;
    private static final long SEED = 20261215L;
    private static final int EVEN_DELAY = 5, MAX_DELAY = 19;

    private boolean events, compareClock, extended;
    private int delay = -1, budget = BUDGET, workerDelay, workers = 1;
    private Costs costs = Costs.ZERO;
    private Pump pump = Pump.BEFORE;

    private record Scenario(String name, Shape shape, boolean repeat, Config config, Timing timing,
                            int lanes, int depth, int runs, long seed) {
        int path() { return depth + (shape == Shape.FORK_JOIN ? 2 : 0); }
    }

    public static void main(String[] args) {
        boolean large = false, stress = false, reportOnly = false;
        String filter = null, network = null;
        int samples = 1;
        long seed = SEED;
        var suite = new JitScaleTest();
        for (String arg : args) {
            if (arg.equals("--large")) large = true;
            else if (arg.equals("--stress")) stress = true;
            else if (arg.equals("--report-only")) reportOnly = true;
            else if (arg.startsWith("--case=")) filter = arg.substring(7);
            else if (arg.startsWith("--seeds=")) samples = Integer.parseInt(arg.substring(8));
            else if (arg.startsWith("--seed=")) seed = Long.parseLong(arg.substring(7));
            else if (arg.startsWith("--network=")) network = arg.substring(10);
            else suite.clockOption(arg);
        }
        if (suite.budget < 1 || suite.workers < 1 || samples < 1 || large && (stress || samples != 1 || seed != SEED) ||
                network != null && (large || stress || filter != null))
            throw new IllegalArgumentException("Invalid tier, budget or seed range");
        if (network != null) suite.extended = true;
        if (suite.extended) {
            System.out.printf("CLOCK events=%b compare=%b budget=%d delay=%d pump=%s workers=%d workerDelay=%d costs=%d,%d,%d,%d,%d,%d%n",
                    suite.events, suite.compareClock, suite.budget, suite.delay, suite.pump, suite.workers, suite.workerDelay,
                    suite.costs.tickNanos(), suite.costs.checkNanos(), suite.costs.probeNanos(), suite.costs.dispatchNanos(),
                    suite.costs.receiptNanos(), suite.costs.workerNanos());
        }
        for (int sample = 0; sample < samples; sample++) {
            long current = seed + sample;
            var rows = network != null ? List.of(custom(network, current)) :
                    large ? largeCases() : stress ? stressCases(current) : matrix(current);
            for (var s : rows) {
                if (filter == null || filter.equals(s.name)) suite.compare(s, current);
            }
        }
        check(suite.cases > 0, "No matching case");
        System.out.printf("SUMMARY tier=%s seed=%d cases=%d nodes=%d graphPushes=%d jitPushes=%d " +
                        "faster=%d equal=%d slower=%d violations=%d%n",
                network != null ? "custom" : large ? "large" : stress ? "stress" : "quick",
                seed, suite.cases, suite.nodes, suite.graphPushes,
                suite.jitPushes, suite.faster, suite.cases - suite.faster - suite.slower, suite.slower, suite.violations.size());
        if (!suite.violations.isEmpty()) {
            if (!reportOnly) throw new AssertionError(suite.violations);
            System.out.println("JitScaleTest timing violations " + suite.violations);
        } else System.out.println("JitScaleTest PASS");
    }

    private void clockOption(String arg) {
        extended = true;
        if (arg.equals("--events")) events = true;
        else if (arg.equals("--compare-clock")) compareClock = events = true;
        else if (arg.startsWith("--delay=")) delay = nonnegative(arg.substring(8));
        else if (arg.startsWith("--budget=")) budget = Integer.parseInt(arg.substring(9));
        else if (arg.startsWith("--workers=")) workers = Integer.parseInt(arg.substring(10));
        else if (arg.startsWith("--worker-delay=")) workerDelay = nonnegative(arg.substring(15));
        else if (arg.startsWith("--pump=")) pump = Pump.valueOf(arg.substring(7).toUpperCase(Locale.ROOT));
        else if (arg.startsWith("--costs=")) {
            var fields = arg.substring(8).split(",", -1);
            if (fields.length != 6) throw new IllegalArgumentException("Expected tick,check,probe,dispatch,receipt,worker");
            costs = new Costs(Long.parseLong(fields[0]), Long.parseLong(fields[1]), Long.parseLong(fields[2]),
                    Long.parseLong(fields[3]), Long.parseLong(fields[4]), Long.parseLong(fields[5]));
        } else throw new IllegalArgumentException(arg);
    }

    private static int nonnegative(String value) {
        int number = Integer.parseInt(value);
        if (number < 0) throw new IllegalArgumentException("Expected a nonnegative value, got " + value);
        return number;
    }

    private static Scenario custom(String spec, long seed) {
        var fields = spec.split(",", -1);
        if (fields.length != 4) throw new IllegalArgumentException("Expected shape,lanes,depth,runs");
        var shape = Shape.valueOf(fields[0].toUpperCase(Locale.ROOT));
        int lanes = Integer.parseInt(fields[1]), depth = Integer.parseInt(fields[2]), runs = Integer.parseInt(fields[3]);
        long nodes = (long) lanes * depth + (shape == Shape.FORK_JOIN ? 2 : 0);
        if (lanes < 1 || depth < 1 || runs < 1 || shape == Shape.LINE && lanes != 1 || nodes > Integer.MAX_VALUE / runs)
            throw new IllegalArgumentException("Invalid dimensions or dispatch count " + spec);
        return new Scenario("custom_" + shape + "_" + lanes + "x" + depth + "x" + runs, shape, false,
                Config.NONE, Timing.EVEN, lanes, depth, runs, seed);
    }

    private static List<Scenario> matrix(long seedStart) {
        var random = new SplittableRandom(seedStart);
        var rows = new ArrayList<Scenario>();
        for (var shape : Shape.values()) for (var timing : Timing.values()) {
            int lanes = shape == Shape.LINE ? 1 : random.nextInt(2, 5);
            int depth = shape == Shape.LINE ? random.nextInt(8, 17) : random.nextInt(2, 7);
            int runs = random.nextInt(12, 25);
            long seed = random.nextLong();
            // The six representations of this line see identical provider profiles.
            for (var config : Config.values()) for (boolean repeat : new boolean[] {false, true}) {
                String name = shape + "_" + timing + "_" + config + (repeat ? "_repeat" : "_flat");
                rows.add(new Scenario(name, shape, repeat, config, timing, lanes, depth, runs, seed));
            }
        }
        return rows;
    }

    private static List<Scenario> largeCases() {
        return List.of(
                new Scenario("wide10000", Shape.PARALLEL, false, Config.NONE, Timing.EVEN, 10000, 1, 1, SEED),
                new Scenario("deep4096", Shape.LINE, false, Config.NONE, Timing.EVEN, 1, 4096, 1, SEED),
                new Scenario("fork1026", Shape.FORK_JOIN, false, Config.CIRCUIT, Timing.BLOCKED, 32, 32, 8, SEED),
                new Scenario("repeat102400", Shape.PARALLEL, true, Config.VIRTUAL, Timing.EVEN, 2, 16, 3200, SEED));
    }

    // Six consecutive seeds cover every shape/timing/config/encoding tuple.
    // Hold the number of roots within one dispatch quantum so start times
    // distinguish a scheduling barrier from saturation of the owner thread.
    private static List<Scenario> stressCases(long seed) {
        var random = new SplittableRandom(seed);
        var rows = new ArrayList<Scenario>();
        for (var shape : Shape.values()) for (var timing : Timing.values()) {
            int variant = Math.floorMod(seed + rows.size(), 6);
            var config = Config.values()[variant / 2];
            boolean repeat = (variant & 1) != 0;
            int lanes = shape == Shape.LINE ? 1 : random.nextInt(16, BUDGET + 1);
            int depth = shape == Shape.LINE ? random.nextInt(1024, 2049) : random.nextInt(64, 97);
            String name = "stress_" + shape + "_" + timing + "_" + config + (repeat ? "_repeat" : "_flat");
            rows.add(new Scenario(name, shape, repeat, config, timing, lanes, depth,
                    random.nextInt(5, 9), random.nextLong()));
        }
        return rows;
    }

    private int cases, faster, slower;
    private long nodes, graphPushes, jitPushes;
    private final List<String> violations = new ArrayList<>();

    private void compare(Scenario s, long seed) {
        System.out.printf("INPUT seed=%d case=%s providerSeed=%d%n", seed, s.name, s.seed);
        var network = new Network(s, delay);
        var graph = run(network, Backend.GRAPH);
        var jit = run(network, Backend.JIT_GRAPH);
        cases++;
        nodes += network.recipes.size();
        graphPushes += graph.dispatches();
        jitPushes += jit.dispatches();
        if (jit.ticks() > graph.ticks()) slower++;
        if (jit.ticks() < graph.ticks()) faster++;
        // In uneven pools a different dispatch phase can miss a retry per stage
        // and the last batch can finish one slow service interval later.
        long slack = s.timing == Timing.EVEN ? 0 : (delay < 0 ? MAX_DELAY : delay) +
                (long) s.path() * GraphJobRuntime.PROVIDER_RETRY_TICKS;
        if (jit.ticks() > graph.ticks() + slack)
            violations.add(seed + "/" + s.name + " ticks " + jit.ticks() + " > " + graph.ticks() + " + " + slack);
    }

    private Result run(Network network, Backend backend) {
        var s = network.scenario;
        int count = network.recipes.size();
        long earliest = s.timing != Timing.EVEN ? 0 : (s.path() + (long) s.runs - 1) * (delay < 0 ? EVEN_DELAY : delay);
        if (earliest > Integer.MAX_VALUE) throw new IllegalArgumentException("Minimum duration exceeds tick range " + earliest);
        int restore = delay != 0 && (s.timing == Timing.BLOCKED || s.timing == Timing.JITTER) ? 1 : -1;
        long interval = Math.max(MAX_DELAY, delay) + (long) GraphJobRuntime.PROVIDER_RETRY_TICKS;
        int maxTicks = (int) Math.min(Integer.MAX_VALUE, 100 + interval * count * s.runs);
        var result = new JitMachineSimulation(network.plan, backend, network.providers)
                .run(budget, maxTicks, restore, events, costs, pump, workerDelay, workers);
        if (compareClock) {
            var reference = new JitMachineSimulation(network.plan, backend, network.providers)
                    .run(budget, maxTicks, restore, false, costs, pump, workerDelay, workers);
            // The skipped span is the only implementation detail outside the simulated host.
            var normalized = new Result(result.ticks(), result.dispatches(), result.checks(), result.peakFlights(),
                    result.partialGrants(), result.reordered(), result.machines(), result.refunds(), result.probes(),
                    result.receipts(), result.workerTasks(), result.ownerNanos(), result.workerNanos(), result.templates(), 0);
            if (!reference.equals(normalized))
                throw new AssertionError(s.name + " " + backend + " tick=" + reference + " event=" + result);
        }
        int lastFirst = 0, lastRoot = 0;
        long idle = 0, probes = 0;
        var refunds = new LinkedHashMap<String, Long>();
        if (s.config == Config.VIRTUAL) refunds.put("token", 1L);
        for (var entry : result.machines().entrySet()) {
            String id = entry.getKey();
            var m = entry.getValue();
            var p = network.providers.get(id);
            check(m.first() >= p.onlineAt() && m.finish() <= result.ticks() && m.peak() <= p.slots() &&
                    m.idle() >= 0 && m.pushes() > 0 && m.pushes() <= s.runs, s.name + " invalid service on " + id);
            if (s.config == Config.CIRCUIT && m.pushes() < s.runs) refunds.put("c" + id, (long) s.runs - m.pushes());
            lastFirst = Math.max(lastFirst, m.first());
            if (network.recipes.get(id).inputs().containsKey("raw")) lastRoot = Math.max(lastRoot, m.first());
            idle += m.idle();
            probes += m.probes();
        }
        check(refunds.equals(result.refunds()), s.name + " configuration balance");
        if (s.timing != Timing.PARTIAL)
            check(result.dispatches() == (long) count * s.runs, s.name + " one run per dispatch");
        if (s.timing == Timing.PARTIAL && !s.repeat)
            check(result.partialGrants() > 0, s.name + " no partial grant exercised");
        check(result.ticks() >= earliest, s.name + " service lower bound");
        // The historical start and saturation targets assume the default deadline,
        // dispatch budget and retry cadence. Custom service profiles retain physical bounds.
        if (s.timing == Timing.EVEN && delay < 0 && budget == BUDGET && costs.equals(Costs.ZERO)) {
            // All roots are funded and appear first in the witness. No root may
            // be left behind a second full round of work on an unrelated line.
            int roots = s.shape == Shape.FORK_JOIN ? 1 : s.lanes;
            int latest = (roots - 1) / BUDGET;
            if (lastRoot > latest) violations.add(s.name + " " + backend + " last root " + lastRoot + " > " + latest);
            if (count <= BUDGET && result.ticks() > earliest)
                violations.add(s.name + " " + backend + " unfilled line " + result.ticks() + " > " + earliest);
        }
        String metrics = extended ? " executed=" + result.executedTicks() + " skipped=" + result.skippedTicks() +
                " receipts=" + result.receipts() + " workerTasks=" + result.workerTasks() +
                " ownerNanos=" + result.ownerNanos() + " workerNanos=" + result.workerNanos() +
                " submitted=" + result.templates().submitted() + " installed=" + result.templates().installed() +
                " applied=" + result.templates().applied() : "";
        System.out.printf("SCALE case=%s backend=%s nodes=%d lanes=%d depth=%d runs=%d ticks=%d checks=%d " +
                        "pushes=%d peak=%d partial=%d reordered=%d lastRoot=%d lastFirst=%d idle=%d probes=%d%s%n",
                s.name, backend, count, s.lanes, s.depth, s.runs, result.ticks(), result.checks(),
                result.dispatches(), result.peakFlights(), result.partialGrants(), result.reordered(),
                lastRoot, lastFirst, idle, probes, metrics);
        return result;
    }

    private static final class Network {
        final Scenario scenario;
        final GraphPlan<String> plan;
        final Map<String, Provider> providers = new LinkedHashMap<>();
        final Map<String, GraphRecipe<String>> recipes = new LinkedHashMap<>();
        final Map<String, Long> initial = new LinkedHashMap<>();
        final List<PlanStep> word = new ArrayList<>();
        final SplittableRandom random;
        final int uniformDelay;

        Network(Scenario s, int uniformDelay) {
            scenario = s;
            this.uniformDelay = uniformDelay;
            random = new SplittableRandom(s.seed);
            boolean fork = s.shape == Shape.FORK_JOIN;
            long total = (long) s.runs * (fork ? 1 : s.lanes);
            initial.put("raw", total);
            if (fork) {
                var ports = new LinkedHashMap<String, Long>();
                for (int lane = 0; lane < s.lanes; lane++) ports.put(key(0, lane), 1L);
                add(List.of("raw"), ports);
            }
            // Stage-major order puts the independent sources first.
            for (int depth = 0; depth < s.depth; depth++) for (int lane = 0; lane < s.lanes; lane++) {
                String input = !fork && depth == 0 ? "raw" : key(depth, lane);
                String output = !fork && depth == s.depth - 1 ? "out" : key(depth + 1, lane);
                add(List.of(input), Map.of(output, 1L));
            }
            if (fork) {
                var inputs = new ArrayList<String>();
                for (int lane = 0; lane < s.lanes; lane++) inputs.add(key(s.depth, lane));
                add(inputs, Map.of("out", 1L));
            }
            PlanStep steps = new PlanStep.Sequence(word);
            if (s.repeat) steps = new PlanStep.Repeat(steps, s.runs);
            plan = new GraphPlan<>("out", total, false, steps, recipes, initial,
                    Map.of(), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
        }

        private String key(int depth, int lane) { return "k" + depth + "_" + lane; }

        private void add(List<String> inputs, Map<String, Long> products) {
            int index = word.size();
            String id = "r" + index;
            var slots = new ArrayList<GraphRecipe.Slot<String>>();
            for (var key : inputs) slots.add(new GraphRecipe.Slot<>(key, 1, slots.size()));
            var outputs = new LinkedHashMap<>(products);
            if (scenario.config == Config.CIRCUIT) {
                slots.add(new GraphRecipe.Slot<>("c" + id, 1, slots.size(), true));
                initial.put("c" + id, (long) scenario.runs);
            } else if (scenario.config == Config.VIRTUAL) {
                slots.add(new GraphRecipe.Slot<>("token", 1, slots.size(), true, true));
                initial.put("token", 1L);
                outputs.put("token", 1L);
            }
            recipes.put(id, new GraphRecipe<>(id, id, slots, outputs));
            word.add(new PlanStep.Batch(id, scenario.repeat ? 1 : scenario.runs));
            int sampled = random.nextInt(4, MAX_DELAY + 1);
            int delay = uniformDelay < 0 ? sampled : uniformDelay;
            providers.put(id, switch (scenario.timing) {
                case EVEN -> new Provider(id, uniformDelay < 0 ? EVEN_DELAY : uniformDelay);
                case JITTER -> new Provider(id, 2, 1, n -> uniformDelay < 0 && n % 2 == 0 ? 2 : delay, 0);
                case PARTIAL -> new Provider(id, 1, random.nextInt(2, 5), n -> delay, 0);
                case BLOCKED -> new Provider(id, 1, 1, n -> delay, index == 1 ? 47 : 0);
            });
        }
    }

    private static void check(boolean ok, String message) { if (!ok) throw new AssertionError(message); }
}
