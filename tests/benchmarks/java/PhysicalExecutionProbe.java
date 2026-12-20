// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;

import org.cgse.core.GraphJobRuntime.Backend;
import org.cgse.core.JitMachineSimulation.Costs;
import org.cgse.core.JitMachineSimulation.Provider;
import org.cgse.core.JitMachineSimulation.Pump;

/** Run the same certified order on either execution backend, independently of planning success. */
public final class PhysicalExecutionProbe {
    private static final long SEED = Long.getLong("seed", 92746217L);
    private static final int TICKS = Integer.getInteger("ticks", 1_000_000);
    private static final int RESTORE = Integer.getInteger("restore", -1);
    private static final boolean FAST = !Boolean.getBoolean("fullTicks");
    private static final boolean TRACE = Boolean.getBoolean("trace");
    private static final Backend BACKEND = Backend.valueOf(System.getProperty("backend", "JIT_GRAPH"));
    private static final Pump WORKERS = Pump.valueOf(System.getProperty("pump", "AFTER"));
    private static final com.sun.management.ThreadMXBean BEAN =
            (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();

    private static long bytes() {
        return BEAN.getThreadAllocatedBytes(Thread.currentThread().getId());
    }

    private static final class TickMeter implements JitMachineSimulation.Meter {
        long start, before, elapsed, allocated;

        public void start() {
            before = bytes();
            start = System.nanoTime();
        }

        public void stop() {
            elapsed += System.nanoTime() - start;
            allocated += bytes() - before;
        }
    }

    private static Map<String, Long> port(String spec) {
        var amounts = new LinkedHashMap<String, Long>();
        if (!spec.isEmpty()) for (var pair : spec.split(",")) {
            int split = pair.indexOf('=');
            long n = Long.parseLong(pair.substring(split + 1));
            if (n <= 0 || amounts.put(pair.substring(0, split), n) != null)
                throw new IllegalArgumentException(spec);
        }
        return amounts;
    }

    private static void execute(String[] fields, boolean shared, boolean warmup) {
        var random = new SplittableRandom(Long.parseUnsignedLong(fields[0].substring(0, 16), 16) ^ SEED);
        int budget = 1 << random.nextInt(1, 7);
        int slots = random.nextInt(1, 4);
        var recipes = new LinkedHashMap<String, GraphRecipe<String>>();
        var machines = new LinkedHashMap<String, Provider>();
        int groups = Math.max(1, (fields.length - 6) / 4);
        for (int i = 6; i < fields.length; i++) {
            var rule = fields[i].split(";");
            var inputs = new ArrayList<GraphRecipe.Slot<String>>();
            for (int j = 2; j < rule.length; j++) {
                var slot = port(rule[j]);
                if (slot.size() != 1) throw new IllegalArgumentException("not a concrete binding");
                var pair = slot.entrySet().iterator().next();
                inputs.add(new GraphRecipe.Slot<>(pair.getKey(), pair.getValue(), j - 2));
            }
            String id = Integer.toString(i - 6);
            recipes.put(id, new GraphRecipe<>(id, rule[0], inputs, port(rule[1])));
            String provider = shared ? "p" + Integer.parseInt(rule[0]) % groups : id;
            int lot = random.nextInt(1, 10), delay = random.nextInt(4, 27), phase = random.nextInt(7);
            machines.put(id, new Provider(provider, slots, lot, n -> n % 7 == phase ? 3 : delay, 0));
        }
        var turn = new ArrayList<PlanStep>();
        for (var id : fields[5].split(",")) turn.add(new PlanStep.Batch(id, 1));
        PlanStep word = new PlanStep.Sequence(turn);
        long copies = Long.parseLong(fields[4]);
        if (copies != 1) word = new PlanStep.Repeat(word, copies);
        var plan = new GraphPlan<>("T", Long.parseLong(fields[1]), false, word, recipes,
                port(fields[2]), Map.of(), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
        PlanVerifier.verify(plan);
        PlanVerifier.verifyRuntimeInventory(plan);
        long before = bytes(), start = System.nanoTime();
        var host = new JitMachineSimulation(plan, BACKEND, machines);
        long init = System.nanoTime() - start, setup = bytes() - before;
        var meter = new TickMeter();
        host.measure(meter);
        var trace = TRACE && !warmup ? host.traceDispatches() : List.of();
        before = bytes();
        start = System.nanoTime();
        JitMachineSimulation.Result result;
        try {
            result = host.run(budget, TICKS, RESTORE, FAST, Costs.ZERO, WORKERS, 2, 3);
        } finally {
            if (TRACE && !warmup) {
                System.err.println(fields[0] + " shared=" + shared);
                trace.forEach(System.err::println);
            }
        }
        long elapsed = System.nanoTime() - start, run = bytes() - before;
        if (!port(fields[3]).equals(result.refunds())) throw new AssertionError("refunds " + result.refunds());
        if (warmup) return;
        long idle = 0, busy = 0;
        for (var m : result.machines().values()) {
            idle += m.idle();
            busy += m.busy();
        }
        long unused = (long) slots * result.machines().size() * result.ticks() - busy;
        System.out.printf("%s\t%s\t%s\t%d\t%d\t%d\t%d\t%d\t%d\t%d\t%d\t%d\t%d\t%d\t%d\t%d\t%d\t%d%n",
                fields[0], shared ? "shared" : "private", BACKEND, result.ticks(), idle, unused,
                result.checks(), result.probes(), result.dispatches(), result.workerTasks(), init, setup,
                elapsed, run, result.partialGrants(), result.reordered(), meter.elapsed, meter.allocated);
    }

    public static void main(String[] args) throws Exception {
        int failures = 0;
        System.out.println("id\tpools\tbackend\tticks\tidle\tunused\tchecks\tprobes\tpushes\ttasks"
                + "\tinit_ns\tinit_bytes\trun_ns\trun_bytes\tpartial\treordered\tdispatch_ns\tdispatch_bytes");
        int warm = Integer.getInteger("warm", 0);
        if (warm > 0) {
            try (var in = Files.newBufferedReader(Path.of(args[0]))) {
                for (String line; warm-- > 0 && (line = in.readLine()) != null;) {
                    var fields = line.split("\t", -1);
                    execute(fields, false, true);
                    execute(fields, true, true);
                }
            }
        }
        try (var in = Files.newBufferedReader(Path.of(args[0]))) {
            for (String line; (line = in.readLine()) != null;) {
                var fields = line.split("\t", -1);
                for (boolean shared : new boolean[] {false, true}) {
                    try {
                        execute(fields, shared, false);
                    } catch (RuntimeException | AssertionError e) {
                        System.err.println(fields[0] + " shared=" + shared);
                        e.printStackTrace(System.err);
                        failures++;
                    }
                }
            }
        }
        if (failures > 0) throw new AssertionError("Failed executions: " + failures);
    }
}
