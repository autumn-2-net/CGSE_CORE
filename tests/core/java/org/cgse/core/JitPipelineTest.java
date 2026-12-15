// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.ToLongFunction;
import java.util.stream.Collectors;

import org.cgse.core.GraphJobRuntime.Backend;
import org.cgse.core.JitMachineSimulation.Machine;
import org.cgse.core.JitMachineSimulation.Provider;
import org.cgse.core.JitMachineSimulation.Result;

/** Logical machine ticks from the first dispatch opportunity through settlement. */
public final class JitPipelineTest {
    private static final int RUNS = 32, DELAY = 20, BUDGET = 8;
    private enum Config { NONE, FIRST, MIDDLE, ALL, VIRTUAL }
    private final List<String> regressions = new ArrayList<>();

    public static void main(String[] args) {
        var suite = new JitPipelineTest();
        for (int width : new int[] {3, 4, 8, 16}) {
            for (boolean repeat : new boolean[] {false, true}) {
                for (var config : Config.values()) {
                    if (!repeat && width > 3 && config != Config.NONE) continue;
                    suite.pipeline(width, repeat, config);
                }
            }
        }
        suite.providerLimits();
        if (!suite.regressions.isEmpty()) {
            if (!List.of(args).contains("--report-only")) throw new AssertionError(suite.regressions);
            System.out.println("JitPipelineTest timing regressions " + suite.regressions);
        } else System.out.println("JitPipelineTest PASS");
    }

    private void pipeline(int width, boolean repeat, Config config) {
        String name = (repeat ? "repeat" : "flat") + width + "_" + config;
        var plan = line(width, repeat, config);
        var providers = new LinkedHashMap<String, Provider>();
        for (String id : plan.recipes().keySet()) providers.put(id, new Provider(id, DELAY));
        compare(name, plan, providers, -1, result -> {
            check(result.dispatches() == width * RUNS, name + " one run per push");
            check(result.refunds().equals(config == Config.VIRTUAL ? Map.of("token", 1L) : Map.of()),
                    name + " configuration balance");
            int index = 0;
            for (var m : result.machines().values()) {
                check(m.first() >= index++ * DELAY && m.busy() == RUNS * DELAY && m.idle() >= 0 &&
                        m.peak() == 1 && m.pushes() == RUNS, name + " machine time " + m);
            }
            check(result.ticks() >= (RUNS + width - 1) * DELAY, name + " impossible completion");
        });
    }

    private void providerLimits() {
        var shared = new Provider("shared", DELAY);
        var middle = new Provider("r1", DELAY);
        var first = new Provider("r0", DELAY);
        var last = new Provider("r2", DELAY);
        var repeated = line(3, true, Config.ALL);
        compare("shared", repeated, Map.of("r0", shared, "r1", middle, "r2", shared), -1, r -> {
            var pool = r.machines().get("shared");
            check(pool.pushes() == 2 * RUNS && pool.peak() == 1 && r.peakFlights() <= 2, "shared provider");
        });

        var offline = new Provider("r1", 1, 1, n -> DELAY, 87);
        compare("blocked", repeated, Map.of("r0", first, "r1", offline, "r2", last), -1, r -> {
            var pool = r.machines().get("r1");
            check(pool.first() >= 87 && pool.probes() > pool.pushes(), "offline provider");
        });

        compare("restore", repeated, Map.of("r0", first, "r1", middle, "r2", last), 55,
                r -> check(r.refunds().isEmpty() && r.dispatches() == 3 * RUNS, "restored suffix"));

        // A partial grant consumes exactly one physical circuit for that push.
        var bulk = new Provider("r0", 1, 3, n -> DELAY, 0);
        compare("partial", line(3, false, Config.FIRST), Map.of("r0", bulk, "r1", middle, "r2", last), 27, r -> {
            int pushes = r.machines().get("r0").pushes();
            check(r.partialGrants() > 0 && pushes == (RUNS + 2) / 3, "partial grants");
            check(r.refunds().equals(Map.of("circuit0", (long) RUNS - pushes)), "one circuit per push");
        });

        // Two independent slots. A later batch completes before the first
        // while the saved CPU still owns the receipts of both.
        var dual = new Provider("r0", 2, 1, n -> n % 2 == 0 ? 7 : DELAY, 0);
        compare("reordered", line(3, false, Config.VIRTUAL), Map.of("r0", dual, "r1", middle, "r2", last), 4, r -> {
            check(r.machines().get("r0").peak() == 2 && r.reordered() > 0, "out-of-order returns");
            check(r.refunds().equals(Map.of("token", 1L)), "one virtual token");
        });
    }

    private void compare(String name, GraphPlan<String> plan, Map<String, Provider> providers, int restoreAt,
                         Consumer<Result> verify) {
        var graph = run(name, plan, providers, Backend.GRAPH, restoreAt);
        var jit = run(name, plan, providers, Backend.JIT_GRAPH, restoreAt);
        verify.accept(graph);
        verify.accept(jit);
        if (jit.ticks() > graph.ticks()) regressions.add(name + " " + jit.ticks() + " > " + graph.ticks());
    }

    private static GraphPlan<String> line(int width, boolean repeat, Config config) {
        var recipes = new LinkedHashMap<String, GraphRecipe<String>>();
        var word = new ArrayList<PlanStep>();
        var initial = new LinkedHashMap<String, Long>();
        initial.put("k0", (long) RUNS);
        for (int i = 0; i < width; i++) {
            String id = "r" + i;
            var slots = new ArrayList<GraphRecipe.Slot<String>>();
            slots.add(new GraphRecipe.Slot<>("k" + i, 1, 0));
            var outputs = new LinkedHashMap<String, Long>();
            outputs.put("k" + (i + 1), 1L);
            if (config == Config.ALL || config == Config.FIRST && i == 0 ||
                    config == Config.MIDDLE && i == width / 2) {
                slots.add(new GraphRecipe.Slot<>("circuit" + i, 1, 1, true));
                initial.put("circuit" + i, (long) RUNS);
            } else if (config == Config.VIRTUAL) {
                slots.add(new GraphRecipe.Slot<>("token", 1, 1, true, true));
                initial.put("token", 1L);
                outputs.put("token", 1L);
            }
            recipes.put(id, new GraphRecipe<>(id, id, slots, outputs));
            word.add(new PlanStep.Batch(id, repeat ? 1 : RUNS));
        }
        PlanStep steps = new PlanStep.Sequence(word);
        if (repeat) steps = new PlanStep.Repeat(steps, RUNS);
        return new GraphPlan<>("k" + width, RUNS, false, steps, recipes, initial,
                Map.of(), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
    }

    private static Result run(String name, GraphPlan<String> plan, Map<String, Provider> providers,
                              Backend backend, int restoreAt) {
        var r = new JitMachineSimulation(plan, backend, providers).run(BUDGET, 20000, restoreAt);
        System.out.printf("SIM case=%s backend=%s ticks=%d checks=%d pushes=%d first=%s idle=%s finish=%s " +
                        "busy=%s probes=%s peak=%d partial=%d reordered=%d%n",
                name, backend, r.ticks(), r.checks(), r.dispatches(), values(r, Machine::first),
                values(r, Machine::idle), values(r, Machine::finish), values(r, Machine::busy),
                values(r, Machine::probes), r.peakFlights(), r.partialGrants(), r.reordered());
        return r;
    }

    private static String values(Result r, ToLongFunction<Machine> field) {
        return r.machines().values().stream().map(m -> Long.toString(field.applyAsLong(m)))
                .collect(Collectors.joining(","));
    }

    private static void check(boolean ok, String message) { if (!ok) throw new AssertionError(message); }
}
