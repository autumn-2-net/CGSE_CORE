// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;

/** Exact inputs and model scores, including two overlapping measurement generations. */
public final class JitShadowPlannerTest {
    public static void main(String[] args) throws Exception {
        forecast();
        memoryPressure();
        concurrentWaves();
        joinArrival();
        fanIn();
        uniformLines();
        receiptOnRejection();
        peerProbe(true);
        peerProbe(false);
        System.out.println("JitShadowPlannerTest PASS");
    }

    private static void memoryPressure() {
        var route = new JitShadowPlanner.Route(new int[0], 0, new int[0], 0, 8, false);
        var planner = new JitShadowPlanner(new JitShadowPlanner.Network(
                new JitShadowPlanner.Route[]{route}, 0, false));
        var other = new JitOptimizer.Budget();
        check(other.reserve(64L << 20), "budget already held");
        try {
            for (int i = 0; i < 128; i++) {
                check(!planner.pump(Runnable::run, null, i, true), "submitted without memory");
                check(!planner.observe(0, 2, 8, 0, 0), "collected without memory");
            }
            check(planner.backoffs == 1 && planner.residentBytes() == 0, "repeated failed reservations");
        } finally {
            other.run();
        }
        planner.pump(Runnable::run, null, 128, true);
        check(planner.observe(0, 2, 8, 0, 0) && planner.pump(Runnable::run, null, 129, true),
                "failed to resume when memory freed");
        planner.pump(Runnable::run, null, 130, false);
        check(planner.installed == 1, "lost after memory pressure");
        planner.disable();
    }

    // Publish many disjoint changes while the graph is striped across workers.
    // A sink taking L ticks over 8 waves gives a cost of 8L + d at distance d.
    private static void concurrentWaves() throws Exception {
        int lanes = 256, depth = 16, threads = 4, rounds = 12;
        var rules = new LinkedHashMap<String, GraphRecipe<String>>();
        var word = new ArrayList<PlanStep>();
        for (int lane = 0; lane < lanes; lane++) {
            String in = "raw";
            for (int i = 0; i < depth; i++) {
                String id = Integer.toString(lane * depth + i);
                rules.put(id, step(id, in, i + 1 == depth ? "out" : id));
                word.add(new PlanStep.Batch(id, 8));
                in = id;
            }
        }
        var plan = new GraphPlan<>("out", lanes * 8L, false, new PlanStep.Sequence(word),
                rules, Map.of("raw", lanes * 8L), Map.of(), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
        var graph = plan.executionGraph();
        var stages = graph.project(plan.steps(), plan.patternTimesExact(), rules, key -> 0, true).stages();
        check(graph.network.starts().length == lanes && stages.size() == lanes * depth, "partition");
        var planner = new JitShadowPlanner(graph.network);
        var worker = Executors.newFixedThreadPool(threads);
        var tasks = new ArrayDeque<Runnable>();
        planner.pump(tasks::add, null, 0, true);
        try {
            for (int round = 1; round <= rounds; round++) {
                for (var stage : stages) if (stage.depth() == 1) {
                    int lane = Integer.parseInt(stage.recipe()) / depth;
                    planner.observe(stage.ordinal(), round + lane, 8, 0, 0);
                }
                for (int i = 0; i < threads; i++)
                    check(planner.pump(tasks::add, null, round, true), "worker starved");
                var barrier = new CyclicBarrier(threads);
                while (!tasks.isEmpty()) {
                    var batch = new ArrayList<Future<?>>();
                    boolean together = tasks.size() == threads;
                    while (!tasks.isEmpty()) {
                        var task = tasks.remove();
                        batch.add(worker.submit(() -> {
                            if (together) barrier.await(10, TimeUnit.SECONDS);
                            task.run();
                            return null;
                        }));
                    }
                    for (var f : batch) f.get(10, TimeUnit.SECONDS);
                    for (int i = 0; i < threads && planner.pump(tasks::add, null, round, true); i++) {
                        // Resume only work that yielded its slice.
                    }
                }
                check(planner.installed == round && planner.failures == 0, "missing generation");
                for (var stage : stages) {
                    int lane = Integer.parseInt(stage.recipe()) / depth;
                    check(planner.priority(stage) == 8L * (round + lane) + stage.depth() - 1, "mixed channel");
                }
            }
            System.out.printf("FORECAST threads=%d regions=%d stages=%d generations=%d%n",
                    threads, lanes, stages.size(), planner.installed);
        } finally {
            planner.disable();
            worker.shutdownNow();
        }
    }

    private static GraphRecipe<String> step(String name, String in, String out) {
        return new GraphRecipe<>(name, name, List.of(new GraphRecipe.Slot<>(in, 1)), Map.of(out, 1L));
    }

    private static void forecast() throws Exception {
        var rules = new LinkedHashMap<String, GraphRecipe<String>>();
        rules.put("A", step("A", "ore", "a"));
        rules.put("B", step("B", "a", "b"));
        rules.put("C", step("C", "b", "out"));
        rules.put("D", step("D", "ore", "d"));
        rules.put("E", step("E", "d", "out"));
        var plan = new GraphPlan<>("out", 16, false, new PlanStep.Sequence(rules.keySet().stream()
                .<PlanStep>map(id -> new PlanStep.Batch(id, 8)).toList()), rules, Map.of("ore", 16L),
                Map.of(), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
        var graph = plan.executionGraph();
        var stages = new LinkedHashMap<String, JitExecutionGraph.Stage>();
        graph.project(plan.steps(), plan.patternTimesExact(), plan.recipes(), k -> plan.initial().getOrDefault(k, 0L),
                true).stages().forEach(s -> stages.put(s.recipe(), s));
        var a = stages.get("A");
        var d = stages.get("D");
        int slow = stages.get("E").ordinal();
        var planner = new JitShadowPlanner(graph.network);
        check(planner.priority(a) == 10 && planner.priority(d) == 9, "cold pipeline costs");
        var queue = new ArrayDeque<Runnable>();
        check(!planner.pump(queue::add, null, 0, true), "no measurements");
        planner.observe(slow, 37, 7, 0, 0);
        check(planner.pump(queue::add, null, 1, true), "first copy");
        planner.observe(slow, 1, 1, 37, 4);
        planner.observe(a.ordinal(), 1, 2, 0, 0);
        check(planner.pump(queue::add, null, 2, true) && queue.size() == 2, "second component not admitted");
        check(!planner.pump(queue::add, null, 2, true), "duplicate copy");
        var worker = Executors.newFixedThreadPool(2);
        try {
            var first = queue.remove();
            var second = queue.remove();
            var started = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            var blocked = worker.submit(() -> {
                started.countDown();
                check(release.await(10, TimeUnit.SECONDS), "release");
                first.run();
                return Thread.currentThread();
            });
            check(started.await(10, TimeUnit.SECONDS), "start");
            var peer = worker.submit(() -> {
                second.run();
                return Thread.currentThread();
            }).get(10, TimeUnit.SECONDS);
            check(!planner.pump(queue::add, null, 2, true) && planner.installed == 0 &&
                    planner.priority(d) == 9, "partial component published");
            release.countDown();
            check(blocked.get(10, TimeUnit.SECONDS) != peer, "same thread");
            check(planner.priority(d) == 9, "worker published into live order");
            check(planner.pump(queue::add, null, 3, true), "second generation");
            check(planner.priority(d) == 260 && planner.priority(a) == 10, "measured bottleneck did not propagate");
            worker.submit(queue.remove()).get(10, TimeUnit.SECONDS);
            first.run();
            planner.pump(queue::add, null, 4, false);
            check(planner.priority(d) == 9, "old channel maximum was retained");
            planner.observe(slow, Long.MAX_VALUE, 3, 1, 1);
            check(!planner.pump(task -> { throw new RejectedExecutionException(); }, null, 5, true), "rejection");
            check(planner.pump(queue::add, null, 10, true), "resume");
            queue.remove().run();
            planner.pump(queue::add, null, 11, false);
            check(planner.priority(d) == Long.MAX_VALUE, "priority wrapped");
            for (int i = 0; i < 6; i++) planner.observe(slow, 9, 1, 37, 4);
            check(planner.pump(queue::add, null, 12, true), "pending disable");
            check(planner.pump(queue::add, null, 12, true), "second pending worker");
            planner.disable();
            worker.submit(queue.remove()).get(10, TimeUnit.SECONDS);
            worker.submit(queue.remove()).get(10, TimeUnit.SECONDS);
            check(planner.priority(d) == 9 && planner.residentBytes() == 0 && planner.discarded == 1 &&
                    planner.installed == 3 && planner.rejected == 1, "late result installed");
        } finally {
            worker.shutdownNow();
            planner.disable();
        }
    }

    private static void joinArrival() {
        var rules = new LinkedHashMap<String, GraphRecipe<String>>();
        rules.put("a", step("a", "ore", "a"));
        rules.put("b", step("b", "a", "b"));
        rules.put("c", step("c", "ore", "c"));
        rules.put("join", new GraphRecipe<>("join", "join", List.of(new GraphRecipe.Slot<>("b", 1),
                new GraphRecipe.Slot<>("c", 1)), Map.of("out", 1L)));
        var plan = new GraphPlan<>("out", 8, false, new PlanStep.Sequence(rules.keySet().stream()
                .<PlanStep>map(id -> new PlanStep.Batch(id, 8)).toList()), rules, Map.of("ore", 16L),
                Map.of(), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
        var graph = plan.executionGraph();
        var stages = graph.project(plan.steps(), plan.patternTimesExact(), rules, key -> 0, true).stages();
        var planner = new JitShadowPlanner(graph.network);
        planner.pump(Runnable::run, null, 0, true);
        for (var stage : stages) if (stage.recipe().equals("b")) planner.observe(stage.ordinal(), 7, 8, 0, 0);
        check(planner.pump(Runnable::run, null, 1, true), "join sample");
        planner.pump(Runnable::run, null, 2, false);
        var expected = Map.of("a", 9L, "b", 8L, "c", 2L, "join", 1L);
        for (var stage : stages)
            check(planner.priority(stage) == expected.get(stage.recipe()), "join arrival " + stage.recipe());
        planner.disable();
    }

    private static void fanIn() {
        // 8192 consumers share one material. All producers must see the slower
        // estimate without ever materializing producer-consumer pairs.
        var routes = new JitShadowPlanner.Route[16_384];
        int[] port = {0}, none = {};
        for (int i = 0; i < routes.length; i++) routes[i] = i < routes.length / 2
                ? new JitShadowPlanner.Route(port, 1, none, 0, 1, false)
                : new JitShadowPlanner.Route(none, 0, port, 1, 1, false);
        var planner = new JitShadowPlanner(new JitShadowPlanner.Network(routes, 1, false));
        var queue = new ArrayDeque<Runnable>();
        planner.pump(queue::add, null, 0, true);
        planner.observe(0, 7, 2, 0, 0);
        planner.observe(8000, 11, 5, 0, 0);
        check(planner.pump(queue::add, queue::add, 1, true), "fan-out submission");
        while (!queue.isEmpty()) queue.remove().run();
        planner.pump(queue::add, null, 2, false);
        var source = new JitExecutionGraph.Stage("p", 0, 2, 12_000, 2);
        check(planner.priority(source) == 56 && planner.installed == 1, "shared material");
        planner.disable();
    }

    private static void uniformLines() {
        var rules = new LinkedHashMap<String, GraphRecipe<String>>();
        for (String arm : List.of("left", "right")) {
            rules.put(arm, step(arm, "raw", arm));
            rules.put(arm + "End", step(arm + "End", arm, "out"));
        }
        var plan = new GraphPlan<>("out", 16, false, new PlanStep.Sequence(rules.keySet().stream()
                .<PlanStep>map(id -> new PlanStep.Batch(id, 8)).toList()), rules, Map.of("raw", 16L),
                Map.of(), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
        for (boolean drift : new boolean[] {false, true}) {
            var providers = new LinkedHashMap<String, JitMachineSimulation.Provider>();
            for (var key : rules.keySet()) providers.put(key, new JitMachineSimulation.Provider(key, 1, 1,
                    n -> drift && key.equals("right") && n >= 3 ? 11 : 5, 0));
            var result = new JitMachineSimulation(plan, GraphJobRuntime.Backend.JIT_GRAPH, providers)
                    .run(8, 200, -1, true, JitMachineSimulation.Costs.ZERO, JitMachineSimulation.Pump.AFTER, 1);
            check(result.dispatches() == 32 && (drift ? result.templates().installed() > 0 :
                    result.workerTasks() == 0), "uniform line or changed throughput");
        }
    }

    private static void receiptOnRejection() {
        // An older job returns inside a different provider's rejected handoff.
        // Its sample must survive rollback of just the second provider.
        var plan = new GraphPlan<>("out", 3, false, new PlanStep.Sequence(List.of(new PlanStep.Batch("a", 2),
                new PlanStep.Batch("b", 1), new PlanStep.Batch("end", 2))),
                Map.of("a", step("a", "raw", "mid"), "b", step("b", "raw", "out"), "end", step("end", "mid", "out")),
                Map.of("raw", 3L), Map.of(), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
        var job = new GraphJobRuntime<>(plan, plan.initial(), Map.of(), Map.of(), GraphJobRuntime.Backend.JIT_GRAPH);
        var host = new GraphJobRuntime.Adapter<String>() {
            public long capacity(GraphRecipe<String> recipe, long runs) {
                return job.dispatches() == 0 || recipe.id().equals("b") ? 1 : 0;
            }
            public GraphJobRuntime.Outcome push(GraphRecipe<String> recipe, long runs, Map<String, Long> inputs) {
                if (recipe.id().equals("a")) return GraphJobRuntime.Outcome.ACCEPTED;
                check(recipe.id().equals("b") && job.accept("mid", 1, false) == 1, "reentrant receipt");
                return GraphJobRuntime.Outcome.REJECTED;
            }
            public long deliver(String key, long count) { throw new AssertionError(); }
            public long refund(String key, long count) { throw new AssertionError(); }
        };
        var queue = new ArrayDeque<Runnable>();
        check(job.tick(host, 0, 1, () -> 0) == 1 && !job.requestJitTemplate(queue::add, true), "start sample");
        check(job.tick(host, 1, 1, () -> 0) == 0 && job.expected().isEmpty() &&
                job.owned().equals(Map.of("raw", 2L, "mid", 1L)) && job.dispatches() == 1, "escrow rollback");
        check(job.requestJitTemplate(queue::add, true), "lost service measurement");
        check(job.requestJitTemplate(queue::add, true) && queue.size() == 2, "second region not admitted by job");
        job.cancel();
        while (!queue.isEmpty()) queue.remove().run();
        check(job.jitTemplateMetrics().installed() == 0 && job.jitOptimizationMetrics().residentBytes() == 0,
                "installed after cancellation");
    }

    private static void peerProbe(boolean permitted) {
        var rules = Map.of("feed", new GraphRecipe<>("feed", "feed", List.of(), Map.of("x", 2L)),
                "a", step("a", "x", "y"), "b", step("b", "x", "z"),
                "join", new GraphRecipe<>("join", "join", List.of(new GraphRecipe.Slot<>("y", 1),
                        new GraphRecipe.Slot<>("z", 1)), Map.of("out", 1L)));
        var plan = new GraphPlan<>("out", 1, false, new PlanStep.Sequence(List.of(new PlanStep.Batch("feed", 1),
                new PlanStep.Batch("a", 1), new PlanStep.Batch("b", 1), new PlanStep.Batch("join", 1))),
                rules, Map.of(), Map.of(), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
        var job = new GraphJobRuntime<>(plan, Map.of(), Map.of(), Map.of(), GraphJobRuntime.Backend.JIT_GRAPH);
        class Host implements GraphJobRuntime.Adapter<String> {
            int probes;
            boolean available;
            public long capacity(GraphRecipe<String> recipe, long runs) {
                if (!recipe.id().equals("b")) return 1;
                probes++;
                return available ? 1 : 0;
            }
            public boolean retryOnOutput() { return permitted; }
            public GraphJobRuntime.Outcome push(GraphRecipe<String> recipe, long runs, Map<String, Long> inputs) {
                return GraphJobRuntime.Outcome.ACCEPTED;
            }
            public long deliver(String key, long amount) { return amount; }
            public long refund(String key, long amount) { throw new AssertionError("unexpected surplus"); }
            int tick(int t) { return job.tick(this, t, 8, () -> 0); }
        }
        var host = new Host();
        check(host.tick(0) == 1 && job.accept("x", 2, false) == 2, "feed");
        check(host.tick(1) == 1 && host.probes == 1, "blocked peer");
        check(job.accept("y", 1, true) == 1 && host.tick(2) == 0 && host.probes == 1, "simulated return");
        job.accept("y", 1, false);
        check(host.tick(3) == 0 && host.probes == (permitted ? 2 : 1) && job.held("x") == 1, "veto or false hint");
        host.available = true;
        check(host.tick(5) == 0 && host.tick(6) == 1, "original deadline");
        job.accept("z", 1, false);
        check(host.tick(7) == 1 && job.accept("out", 1, false) == 1, "join");
        host.tick(8);
        check(job.finished() && job.dispatches() == 4, "unsettled peer");
    }

    private static void check(boolean valid, String message) {
        if (!valid) throw new AssertionError(message);
    }
}
