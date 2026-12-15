// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Saving a nearly finished long line must not put its old workload ahead of a busy line. */
public final class JitRemainingPriorityTest implements GraphJobRuntime.Adapter<String> {
    private GraphJobRuntime<String> job;
    private boolean warmup;
    private String first;
    private long delivered;

    public static void main(String[] args) {
        new JitRemainingPriorityTest().reload();
        compact();
        withoutWorker();
        System.out.println("JitRemainingPriorityTest PASS");
    }

    private static GraphRecipe<String> recipe(String id, String input, String output) {
        return new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>(input, 1)), Map.of(output, 1L));
    }

    private static GraphPlan<String> lines(long firstBuffer, long... sizes) {
        var rules = new LinkedHashMap<String, GraphRecipe<String>>();
        var stock = new LinkedHashMap<String, Long>();
        var steps = new ArrayList<PlanStep>();
        if (firstBuffer > 0) stock.put("r0", firstBuffer);
        long total = 0;
        for (int i = 0; i < sizes.length; i++) {
            String id = "r" + i;
            stock.put("raw" + i, sizes[i]);
            rules.put(id, recipe(id, "raw" + i, id));
            rules.put(id + "end", recipe(id + "end", id, "out"));
            steps.add(new PlanStep.Batch(id, sizes[i]));
            steps.add(new PlanStep.Batch(id + "end", sizes[i]));
            total += sizes[i];
        }
        return new GraphPlan<>("out", total, false, new PlanStep.Sequence(steps), rules, stock,
                Map.of(), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
    }

    private static GraphJobRuntime<String> start(GraphPlan<String> plan) {
        return new GraphJobRuntime<>(plan, plan.initial(), Map.of(), Map.of(), GraphJobRuntime.Backend.JIT_GRAPH);
    }

    private void reload() {
        var plan = lines(0, 10_000, 100);
        job = start(plan);
        warmup = true;
        check(job.tick(this, 0, 2, () -> 0L) == 2 &&
                job.committedRuns().equals(Map.of("r0", 9999L, "r0end", 9999L)), "warmup");
        var saved = job.snapshot();
        var suffix = new GraphPlan<>("out", 101, false, saved.pendingSteps(), plan.recipes(),
                Map.of("raw0", 1L, "raw1", 100L), Map.of(), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
        var graph = plan.executionGraph();
        var projected = graph.project(saved.pendingSteps(), suffix.patternTimesExact(), plan.recipes(), job::held, false);
        check(projected.network().starts() == graph.network.starts() &&
                projected.network().next() == graph.network.next(), "unchanged component topology was rebuilt");
        for (var stage : projected.stages()) {
            long runs = stage.recipe().startsWith("r0") ? 1 : 100;
            check(stage.priority() == runs + stage.depth() - 1, "stale priority " + stage);
            check(projected.network().routes()[stage.ordinal()].runs() == runs, "stale worker count");
            check(graph.network.routes()[stage.ordinal()].runs() == (runs == 1 ? 10_000 : 100), "shared plan mutated");
        }
        warmup = false;
        for (boolean restore : new boolean[] {true, false}) {
            job = restore ? new GraphJobRuntime<>(saved) : start(suffix);
            first = null;
            delivered = 0;
            check(job.tick(this, 5, 1, () -> 0L) == 1 && "r1".equals(first), "restore=" + restore + " first=" + first);
            for (int t = 6; t < 20 && !job.finished(); t++) job.tick(this, t, 8, () -> 0L);
            check(job.finished() && delivered == job.plan().amount() && job.committedRuns().equals(job.plan().patternTimes()),
                    "lost work on reload");
        }
    }

    private static void compact() {
        // One producer's consumer completed from initial material. Another consumer
        // has no remaining producer. A third line is live and a fourth fully paid.
        var plan = lines(2, 8, 8, 8, 8);
        var pending = new PlanStep.Sequence(List.of(new PlanStep.Batch("r0", 2), new PlanStep.Batch("r1end", 4),
                new PlanStep.Batch("r2", 3), new PlanStep.Batch("r2end", 3)));
        var counts = PlanCountComputation.of(pending);
        var graph = plan.executionGraph();
        var p = graph.project(pending, counts, plan.recipes(), key -> key.equals("r1") ? 4 : 0, false);
        var net = p.network();
        check(net.routes().length == 4 && net.channels() == 1 && net.starts().length == 3 &&
                !net.uniformLines() && graph.network.uniformLines(), "stale component or channel");
        var visited = new boolean[4];
        for (int head : net.starts()) for (int i = head; i >= 0; i = net.next()[i]) {
            check(!visited[i], "duplicate component assignment");
            visited[i] = true;
        }
        var byId = new LinkedHashMap<String, JitExecutionGraph.Stage>();
        for (var stage : p.stages()) {
            byId.put(stage.recipe(), stage);
            var route = net.routes()[stage.ordinal()];
            check(visited[stage.ordinal()] && counts.get(stage.recipe()).longValueExact() == route.runs(), "ordinal");
            if (!stage.recipe().startsWith("r2"))
                check(route.read() == 0 && route.written() == 0 && stage.depth() == 1, "dangling port");
        }
        check(byId.keySet().equals(counts.keySet()), "dead stages");
        var planner = new JitShadowPlanner(net);
        planner.pump(Runnable::run, null, 0, true);
        check(planner.observe(byId.get("r2end").ordinal(), 9, 3, 0, 0), "measurement");
        check(planner.pump(Runnable::run, null, 1, true), "worker");
        planner.pump(Runnable::run, null, 2, false);
        check(planner.installed == 1 && planner.priority(byId.get("r2")) == 28 &&
                planner.priority(byId.get("r0")) == 2 && planner.priority(byId.get("r1end")) == 4, "crossed channels");
        planner.disable();
    }

    private static void withoutWorker() {
        var plan = lines(3, 100);
        var pending = new PlanStep.Batch("r0", 3);
        var p = plan.executionGraph().project(pending, Map.of("r0", BigInteger.valueOf(3)),
                plan.recipes(), key -> 0, false);
        check(p.network() == null && p.stages().size() == 1 && p.stages().get(0).priority() == 3,
                "stale isolated stage");

        // A single wave has no numeric worker model. Both consumers share one
        // channel and the deeper arm must survive irrespective of visit order.
        var rules = Map.of("source", new GraphRecipe<>("source", "source", List.of(), Map.of("x", 2L)),
                "short", recipe("short", "x", "out"), "long", recipe("long", "x", "y"),
                "final", recipe("final", "y", "out"));
        var word = new PlanStep.Sequence(List.of(new PlanStep.Batch("source", 1), new PlanStep.Batch("short", 1),
                new PlanStep.Batch("long", 1), new PlanStep.Batch("final", 1)));
        var fork = new GraphPlan<>("out", 2, false, word, rules, Map.of(), Map.of(), Map.of(),
                GraphPlan.Result.FEASIBLE, 0, 0);
        var restored = fork.executionGraph().project(word, fork.patternTimesExact(), rules, k -> 0, false);
        check(restored.network() == null && restored.stages().get(0).priority() == 3, "lost long arm");
    }

    public long capacity(GraphRecipe<String> recipe, long requested) {
        if (!warmup) return requested;
        return recipe.id().startsWith("r0") && requested > 1 ? Math.min(requested, 9999) : 0;
    }

    public GraphJobRuntime.Outcome push(GraphRecipe<String> recipe, long runs, Map<String, Long> inputs) {
        if (first == null) first = recipe.id();
        check(inputs.equals(recipe.dispatchInputs(runs)), "payment");
        recipe.executionOutputs().forEach((key, n) -> check(job.accept(key, n * runs, false) == n * runs, "return"));
        return GraphJobRuntime.Outcome.ACCEPTED;
    }

    public long deliver(String key, long n) { delivered += n; return n; }
    public long refund(String key, long n) { throw new AssertionError("unexpected refund " + key); }
    private static void check(boolean ok, String message) { if (!ok) throw new AssertionError(message); }
}
