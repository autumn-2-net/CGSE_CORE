// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/** Exercise the solver handoff, exact residual projection, and negative safety cases. */
public final class JitExecutionGraphTest {
    public static void main(String[] args) throws Exception {
        publication();
        orderAndBinding();
        guards();
        hugeCount();
        exactHeadroom();
        sharedPowers();
        System.out.println("JitExecutionGraphTest PASS");
    }

    private static PlanningBudget budget(long cache) {
        return new PlanningBudget(0, 60_000_000, 60_000_000, cache, 128L << 20, () -> false, System::nanoTime);
    }

    private static void publication() throws Exception {
        var catalog = new ArrayList<CapturedCatalog.Entry<String>>();
        var recipes = new ArrayList<GraphRecipe<String>>();
        for (int i = 0; i < 5; i++) {
            String from = "k" + i, to = "k" + (i + 1), id = "r" + i;
            recipes.add(recipe(id, from, to));
            var input = new CapturedRecipe.Candidate<>(new CapturedRecipe.Amount<>(from, 1), null, false);
            var pattern = new CapturedRecipe<>(List.of(new CapturedRecipe.Input<>(1, List.of(input))),
                    List.of(new CapturedRecipe.Amount<>(to, 1)), false, false);
            catalog.add(new CapturedCatalog.Entry<>(id, id, pattern));
        }
        for (boolean symbolic : List.of(false, true)) for (long cache : List.of(0L, 8192L)) {
            var budget = budget(cache);
            var request = new RequestPlanningWork<>(new GraphCompiler<>(recipes),
                    symbolic ? new CapturedCatalog<>(catalog) : null, "k5", 32, Map.of("k0", 32L), Set.of(),
                    null, false, false, "DEFAULT", CatalystPolicy.MINIMAL, true, false, budget, () -> false,
                    report -> { throw new AssertionError("Unexpected restricted solve"); });
            GraphPlan<String> plan;
            try (var scheduler = new PlanningScheduler(1, 2, 1024, 2_000_000)) {
                plan = scheduler.submit(request, budget).get(20, TimeUnit.SECONDS);
            }
            check(plan.status().executable() && plan.patternTimesExact().size() == 5, "missing solved bindings");
            var probe = budget(8192);
            JitIndexBuildTest.prepare(plan, probe);
            check((probe.cachePreparationWork() == 0) == (cache != 0), "unexpected cache handoff");
            check(probe.cacheAccessWork() > 0 && probe.searchWork() == 0 && probe.compilationWork() == 0,
                    "JIT lookup charged planning");
            var hot = budget(0);
            JitIndexBuildTest.prepare(plan, hot);
            check(hot.cacheAccessWork() > 0 && hot.cachePreparationWork() == 0 &&
                    hot.searchWork() == 0 && hot.compilationWork() == 0, "hot graph preparation repeated");
            var time = new java.util.concurrent.atomic.AtomicLong();
            var expired = new PlanningBudget(1, 1, 1, 0, 4096, () -> false, time::get);
            expired.start();
            time.set(1_000_001L);
            JitIndexBuildTest.prepare(plan, expired);
            check(expired.cacheAccessWork() == 0, "deadline ignored on hot graph");
            try {
                JitIndexBuildTest.prepare(plan, new PlanningBudget(0, 1, 1, 0, 4096, () -> true, () -> 0L));
                throw new AssertionError("cancelled hot graph lookup ran");
            } catch (java.util.concurrent.CancellationException expected) {}
            check(probe.reservedBytes() == 0 && budget.reservedBytes() == 0, "retained graph scratch");
            var graph = plan.executionGraph();
            check(plan.restrictedChoice().executionGraph() == graph, "annotation lost compiled graph");
            var providers = new LinkedHashMap<String, JitMachineSimulation.Provider>();
            for (var id : plan.recipes().keySet()) providers.put(id, new JitMachineSimulation.Provider(id, 20));
            var result = new JitMachineSimulation(plan, GraphJobRuntime.Backend.JIT_GRAPH, providers).run(8, 3000, 37);
            check(result.ticks() == 720 && result.dispatches() == 160 && plan.executionGraph() == graph, "physical handoff");
        }
    }

    private static GraphRecipe<String> recipe(String id, String from, String to) {
        return new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>(from, 1)), Map.of(to, 1L));
    }

    private static GraphPlan<String> plan(PlanStep steps, Map<String, GraphRecipe<String>> recipes, Map<String, Long> initial) {
        return new GraphPlan<>("out", 1, false, steps, recipes, initial, Map.of(), Map.of(),
                PlanningStatus.funded(), 0, 0);
    }

    private static JitExecutionGraph.Projection<String> projection(GraphPlan<String> p) {
        return p.executionGraph().project(p.steps(), p.patternTimesExact(), p.recipes(),
                k -> p.initial().getOrDefault(k, 0L), true);
    }

    private static void orderAndBinding() {
        // An unselected producer would close a cycle. A selected later writer
        // must precede a consumer in the serialized residual, regardless of id order.
        var steps = new PlanStep.Sequence(List.of(new PlanStep.Batch("end", 1), new PlanStep.Batch("in", 1)));
        var p = plan(steps, Map.of("end", recipe("end", "a", "out"), "in", recipe("in", "raw", "a"),
                "unselected", recipe("unselected", "out", "raw")), Map.of("raw", 1L, "a", 1L));
        var stages = projection(p).stages();
        check(stages.size() == 2 && stages.get(0).recipe().equals("in") && stages.get(0).depth() == 2,
                "wrong selected graph");
        var job = new GraphJobRuntime<>(p, p.initial(), Map.of(), Map.of(), GraphJobRuntime.Backend.JIT_GRAPH);
        check(new PlanCursor(job.snapshot().pendingSteps()).current().recipe().equals("in"), "residual not topological");
        var branched = plan(new PlanStep.Sequence(List.of(new PlanStep.Batch("short", 1),
                        new PlanStep.Batch("long", 1), new PlanStep.Batch("finish", 1))),
                Map.of("short", recipe("short", "a", "side"), "long", recipe("long", "raw", "b"),
                        "finish", recipe("finish", "b", "out")), Map.of("raw", 1L, "a", 1L));
        var q = new JitGraphScheduler<>(branched, branched.steps(), branched.patternTimesExact(),
                k -> branched.initial().getOrDefault(k, 0L));
        q.seedWindows(Map.of(), Map.of(), Map.of(), k -> branched.initial().getOrDefault(k, 0L));
        q.timing.tick(0, true);
        check(q.poll(0).recipe().equals("long"), "critical path queued behind short branch");
        q.retry(1);
        check(q.poll(1).recipe().equals("short"), "missed oldest ready node");
    }

    private static void guards() {
        var pair = new PlanStep.Sequence(List.of(new PlanStep.Batch("a", 1), new PlanStep.Batch("b", 1)));
        var loop = new PlanStep.Repeat(pair, 20);
        var recipes = new LinkedHashMap<String, GraphRecipe<String>>();
        recipes.put("a", recipe("a", "x", "y"));
        recipes.put("b", new GraphRecipe<>("b", "b", List.of(new GraphRecipe.Slot<>("y", 1)), Map.of("x", 1L, "out", 1L)));
        var p = plan(loop, recipes, Map.of("x", 2L));
        check(projection(p).rings().size() == 1 && projection(p).stages().isEmpty(), "token proof");
        var fork = new PlanStep.Sequence(List.of(loop, new PlanStep.Batch("drain", 1)));
        recipes.put("drain", recipe("drain", "x", "out"));
        check(projection(plan(fork, recipes, Map.of("x", 2L))).rings().isEmpty(), "competing token drain");
        recipes.put("a", new GraphRecipe<>("a", "a", List.of(new GraphRecipe.Slot<>("x", 1, 0, true)), Map.of("y", 1L)));
        check(projection(plan(loop, recipes, Map.of("x", 2L))).rings().isEmpty(), "configuration on feedback arc");
        var downstream = Map.of("a", recipe("a", "y", "out"), "b", recipe("b", "x", "y"));
        check(projection(plan(pair, downstream, Map.of("x", 1L, "y", Long.MAX_VALUE))).stages().isEmpty(),
                "producer promoted across a full buffer");
        var first = new GraphRecipe<>("a", "a", List.of(new GraphRecipe.Slot<>("tool", 1, 0, true, true)),
                Map.of("tool", 1L, "out", 1L));
        var mixed = plan(pair, Map.of("a", first, "b", recipe("b", "tool", "side")), Map.of("tool", 1L));
        check(projection(mixed).stages().isEmpty(), "read token consumed early");
    }

    private static void hugeCount() {
        var count = BigInteger.valueOf(Long.MAX_VALUE).add(BigInteger.TEN);
        var recipe = new GraphRecipe<String>("unit", "unit", List.of(), Map.of("out", 1L));
        var p = plan(PlanStep.batch("unit", count), Map.of("unit", recipe), Map.of());
        var q = new JitGraphScheduler<>(p, p.steps(), p.patternTimesExact(), k -> 0L);
        q.seedWindows(Map.of(), Map.of(), Map.of(), k -> 0L);
        check(q.poll(0).runs() == Long.MAX_VALUE, "batch lost width");
        q.accepted(7, k -> 0L);
        check(PlanCountComputation.of(q.snapshot()).get("unit").equals(count.subtract(BigInteger.valueOf(7))),
                "exact count truncated");
    }

    private static void exactHeadroom() {
        // Running the whole chain one unit at a time is legal. Grouping
        // producers ahead of all consumers depends on buffer occupancy.
        var recipes = Map.of("make", new GraphRecipe<String>("make", "make", List.of(), Map.of("y", 1L)),
                "use", recipe("use", "y", "out"));
        var unit = new PlanStep.Sequence(List.of(new PlanStep.Batch("make", 1), new PlanStep.Batch("use", 1)));
        var many = new PlanStep.Repeat(unit, Long.MAX_VALUE);
        var full = plan(many, recipes, Map.of());
        check(projection(full).stages().size() == 2, "exact fit rejected");
        var occupied = plan(many, recipes, Map.of("y", 1L));
        check(projection(occupied).stages().isEmpty(), "long headroom off by one");

        var wide = plan(new PlanStep.Sequence(List.of(many, unit)), recipes, Map.of());
        check(projection(wide).stages().isEmpty(), "wide total truncated");
        for (long live : List.of(0L, 1L)) {
            var saved = wide.executionGraph().project(many, full.patternTimesExact(), recipes,
                    key -> key.equals("y") ? live : 0, false);
            check(saved.stages().size() == (live == 0 ? 2 : 0), "stale total after restoring the suffix");
        }
    }

    private static void sharedPowers() {
        var recipes = new LinkedHashMap<String, GraphRecipe<String>>();
        var parts = new ArrayList<PlanStep>();
        for (int i = 0; i < 1000; i++) {
            String id = "p" + i;
            recipes.put(id, new GraphRecipe<>(id, id, List.of(), Map.of("out", 1L)));
            parts.add(new PlanStep.Batch(id, 1));
        }
        PlanStep word = new PlanStep.Sequence(parts);
        for (int i = 0; i < 101; i++) word = new PlanStep.Repeat(word, Long.MAX_VALUE);
        var p = plan(word, recipes, Map.of());
        var q = new JitGraphScheduler<>(p, word, p.patternTimesExact(), k -> 0L);
        var snapshot = q.snapshot();
        check(PlanCountComputation.of(snapshot).equals(p.patternTimesExact()), "shared exponents lost precision");
        int nodes = 0;
        var stack = new java.util.ArrayDeque<PlanStep>();
        stack.push(snapshot);
        while (!stack.isEmpty()) {
            var step = stack.pop();
            nodes++;
            if (step instanceof PlanStep.Repeat r) stack.push(r.body());
            if (step instanceof PlanStep.Sequence s) stack.addAll(s.children());
        }
        check(nodes <= 1102, "expanded each binding separately on save " + nodes);
    }

    private static void check(boolean ok, String message) { if (!ok) throw new AssertionError(message); }
}
