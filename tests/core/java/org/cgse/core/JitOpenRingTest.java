// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.cgse.core.GraphJobRuntime.Backend;
import org.cgse.core.JitMachineSimulation.Machine;
import org.cgse.core.JitMachineSimulation.Provider;

/** Feedback with a private token and ordinary supply and demand edges on the same component. */
public final class JitOpenRingTest {
    private static final int RUNS = 24, DELAY = 20, BUDGET = 8;
    private enum Form { FLAT, NESTED, REORDERED, UNROLLED, WHOLE }

    public static void main(String[] args) {
        var misses = new ArrayList<String>();
        for (boolean open : new boolean[] {false, true}) {
            for (var form : Form.values()) {
                if (!open && form == Form.WHOLE) continue;
                compare(open, form, 3, -1, misses);
                compare(open, form, 3, 97, misses);
            }
            compare(open, Form.FLAT, 1, -1, misses);
        }
        immediateStall(misses);
        if (misses.isEmpty()) System.out.println("JitOpenRingTest PASS");
        else if (List.of(args).contains("--report-only")) System.out.println("JitOpenRingTest timing misses " + misses);
        else throw new AssertionError(misses);
    }

    // The first machine returns synchronously, but its neighbour is busy.
    // The spare tokens still fund two more firings of A before B accepts.
    private static void immediateStall(List<String> misses) {
        var recipes = new LinkedHashMap<String, GraphRecipe<String>>();
        recipes.put("A", new GraphRecipe<>("A", "A", List.of(new GraphRecipe.Slot<>("token", 1)), Map.of("ab", 1L)));
        recipes.put("B", new GraphRecipe<>("B", "B", List.of(new GraphRecipe.Slot<>("ab", 1)), Map.of("bc", 1L)));
        recipes.put("C", new GraphRecipe<>("C", "C", List.of(new GraphRecipe.Slot<>("bc", 1)),
                Map.of("token", 1L, "out", 1L)));
        var seeds = Map.of("token", 3L);
        var plan = new GraphPlan<>("out", RUNS, true, witness(false, Form.FLAT), recipes,
                seeds, seeds, Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
        var runtime = new GraphJobRuntime<>(plan, seeds, Map.of(), Map.of(), Backend.JIT_GRAPH);
        class Host implements GraphJobRuntime.Adapter<String> {
            int blocked, delivered, refunded;
            boolean busy = true;
            public long capacity(GraphRecipe<String> recipe, long runs) {
                if (busy && recipe.id().equals("B")) {
                    blocked++;
                    return 0;
                }
                return 1;
            }
            public GraphJobRuntime.Outcome push(GraphRecipe<String> recipe, long runs, Map<String, Long> inputs) {
                recipe.executionOutputs().forEach((k, n) -> check(runtime.accept(k, n, false) == n, "return"));
                return GraphJobRuntime.Outcome.ACCEPTED;
            }
            public long deliver(String key, long amount) {
                check(key.equals("out"), key);
                delivered += amount;
                return amount;
            }
            public long refund(String key, long amount) {
                check(key.equals("token"), key);
                refunded += amount;
                return amount;
            }
        }
        var host = new Host();
        int first = runtime.tick(host, 0, BUDGET, () -> 0);
        check(host.blocked == 1 && runtime.held("ab") == first && runtime.held("token") == 3 - first,
                "unexpected probe or loss during immediate stall");
        if (first != 3) misses.add("busy B blocked spare A tokens " + first + "/3");
        host.busy = false;
        for (int t = 1; t < 100 && !runtime.finished(); t++) runtime.tick(host, t, BUDGET, () -> 0);
        check(runtime.finished() && host.delivered == RUNS && host.refunded == 3 &&
                runtime.dispatches() == 3 * RUNS, "lost turn after immediate stall");
        System.out.println("IMMEDIATE busyB firstA=" + first + " delivered=" + host.delivered);
    }

    private static void compare(boolean open, Form form, int tokens, int restoreAt, List<String> misses) {
        String name = (open ? "open" : "closed") + "_" + form + "_" + tokens + (restoreAt < 0 ? "" : "_restore");
        var recipes = new LinkedHashMap<String, GraphRecipe<String>>();
        var seeds = Map.of("token", (long) tokens);
        var initial = new LinkedHashMap<>(seeds);
        var inputs = new ArrayList<GraphRecipe.Slot<String>>();
        inputs.add(new GraphRecipe.Slot<>("token", 1, 0));
        if (open) {
            initial.put("raw", (long) RUNS);
            recipes.put("U", new GraphRecipe<>("U", "U", List.of(new GraphRecipe.Slot<>("raw", 1)), Map.of("part", 1L)));
            inputs.add(new GraphRecipe.Slot<>("part", 1, 1));
        }
        recipes.put("A", new GraphRecipe<>("A", "A", inputs, Map.of("ab", 1L)));
        recipes.put("B", new GraphRecipe<>("B", "B", List.of(new GraphRecipe.Slot<>("ab", 1)), Map.of("bc", 1L)));
        var outputs = new LinkedHashMap<String, Long>();
        outputs.put("token", 1L);
        outputs.put(open ? "piece" : "out", 1L);
        recipes.put("C", new GraphRecipe<>("C", "C", List.of(new GraphRecipe.Slot<>("bc", 1)), outputs));
        if (open) recipes.put("D", new GraphRecipe<>("D", "D", List.of(new GraphRecipe.Slot<>("piece", 1)),
                Map.of("out", 1L)));
        var steps = witness(open, form);
        var summary = SequenceSummary.of(steps, recipes);
        summary.required().forEach((key, need) ->
                check(need.longValueExact() <= initial.getOrDefault(key, 0L), name + " unfunded witness " + key));
        var plan = new GraphPlan<>("out", RUNS, true, steps, recipes, initial, seeds, Map.of(),
                GraphPlan.Result.FEASIBLE, 0, 0);
        var providers = new LinkedHashMap<String, Provider>();
        for (String id : recipes.keySet()) providers.put(id, new Provider(id, DELAY));

        // Three tokens cover the handoff A -> B -> C -> A each tick of machine time.
        // A single token must make all three trips before another A can start.
        int ideal = (recipes.size() + (RUNS - 1) * (tokens == 1 ? 3 : 1)) * DELAY;
        for (var backend : Backend.values()) {
            var r = new JitMachineSimulation(plan, backend, providers).run(BUDGET, 10000, restoreAt);
            String label = name + " " + backend;
            check(r.refunds().equals(seeds), label + " token refund or surplus");
            check(r.dispatches() == recipes.size() * RUNS && r.ticks() >= ideal, label + " physical bound");
            int index = 0;
            for (String id : recipes.keySet()) {
                var m = r.machines().get(id);
                check(m.first() >= index++ * DELAY && m.peak() == 1 && m.pushes() == RUNS &&
                        m.busy() == RUNS * DELAY && m.idle() >= 0, label + " machine " + id);
            }
            long idle = r.machines().values().stream().mapToLong(Machine::idle).sum();
            System.out.printf("OPEN case=%s backend=%s ticks=%d ideal=%d checks=%d pushes=%d peak=%d " +
                            "firstA=%d firstC=%d idle=%d%n", name, backend, r.ticks(), ideal, r.checks(), r.dispatches(),
                    r.peakFlights(), r.machines().get("A").first(), r.machines().get("C").first(), idle);
            if (backend == Backend.JIT_GRAPH && (r.ticks() != ideal || tokens == 3 && idle != 0))
                misses.add(name + " " + r.ticks() + "/" + ideal);
        }
    }

    private static PlanStep witness(boolean open, Form form) {
        var a = new PlanStep.Batch("A", 1);
        var b = new PlanStep.Batch("B", 1);
        var c = new PlanStep.Batch("C", 1);
        var turn = new PlanStep.Sequence(List.of(a, b, c));
        if (form == Form.WHOLE) return new PlanStep.Repeat(new PlanStep.Sequence(List.of(
                new PlanStep.Batch("U", 1), a, b, c, new PlanStep.Batch("D", 1))), RUNS);
        var parts = new ArrayList<PlanStep>();
        if (open) parts.add(new PlanStep.Batch("U", RUNS));
        switch (form) {
            case FLAT -> parts.add(new PlanStep.Repeat(turn, RUNS));
            case NESTED -> parts.add(new PlanStep.Repeat(new PlanStep.Repeat(turn, 4), RUNS / 4));
            // Issue the second A before the first C returns. This needs two initial tokens.
            case REORDERED -> parts.add(new PlanStep.Repeat(new PlanStep.Sequence(List.of(a, b, a, c, b, c)), RUNS / 2));
            case UNROLLED -> {
                for (int i = 0; i < RUNS; i++) parts.addAll(turn.children());
            }
            default -> throw new AssertionError(form);
        }
        if (open) parts.add(new PlanStep.Batch("D", RUNS));
        return parts.size() == 1 ? parts.get(0) : new PlanStep.Sequence(parts);
    }

    private static void check(boolean ok, String reason) {
        if (!ok) throw new AssertionError(reason);
    }
}
