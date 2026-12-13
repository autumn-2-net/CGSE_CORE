// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Material replay, including legacy cursor suffixes and partial provider grants. */
public final class JitPeriodExtractorTest {
    private static final PlanStep.Batch R = new PlanStep.Batch("r", 1);
    private static final PlanStep.Batch G = new PlanStep.Batch("g", 1);
    private static final Map<String, GraphRecipe<String>> RECIPES = Map.of(
            "r", new GraphRecipe<>("r", "forward", List.of(new GraphRecipe.Slot<>("a", 1)), Map.of("b", 1L)),
            "g", new GraphRecipe<>("g", "return", List.of(new GraphRecipe.Slot<>("b", 1)), Map.of("a", 1L, "out", 1L)));

    private static GraphPlan<String> plan(PlanStep root, Map<String, GraphRecipe<String>> recipes) {
        return new GraphPlan<>("out", 256, true, root, recipes, Map.of("a", 16L), Map.of("a", 16L),
                Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
    }

    private static PlanStep.Sequence pairs(int n) {
        var word = new ArrayList<PlanStep>();
        for (int i = 0; i < n; i++) { word.add(R); word.add(G); }
        return new PlanStep.Sequence(word);
    }

    private static JitGraphScheduler<String> scheduler(PlanStep root) {
        return new JitGraphScheduler<>(plan(root, RECIPES), null);
    }

    public static void main(String[] args) {
        for (int n : new int[] {1, 2, 4, 8, 16, 32, 64, 128, 256}) {
            var root = new PlanStep.Repeat(pairs(n), 256 / n);
            replay(root, 16, false);
            replay(root, 3, true);
        }
        replay(new PlanStep.Repeat(new PlanStep.Sequence(List.of(new PlanStep.Repeat(
                new PlanStep.Sequence(List.of(pairs(17), pairs(47))), 2))), 2), 16, true);
        replay(new PlanStep.Sequence(List.of(pairs(32), pairs(224))), 16, false);
        var shared = pairs(64);
        replay(new PlanStep.Sequence(List.of(new PlanStep.Repeat(shared, 2), new PlanStep.Repeat(shared, 2))), 16, false);
        suffix();
        incidentalRepeats();
        boundaries();
        System.out.println("JitPeriodExtractorTest PASS");
    }

    private static void incidentalRepeats() {
        // Random(77123), zero-based samples 6 and 65 of comparePrefixes.
        // Both have two equal pairs immediately before their last batch.
        var recipes = Map.of(
                "r", new GraphRecipe<>("r", "r", List.of(new GraphRecipe.Slot<>("A", 1)), Map.of("B", 1L)),
                "t", new GraphRecipe<>("t", "t", List.of(new GraphRecipe.Slot<>("B", 1)), Map.of("A", 2L)),
                "back", new GraphRecipe<>("back", "back", List.of(new GraphRecipe.Slot<>("B", 1)), Map.of("A", 1L)),
                "end", new GraphRecipe<>("end", "end", List.of(new GraphRecipe.Slot<>("A", 1)), Map.of("Z", 1L)));
        for (String sample : List.of("r1 end3 back2 r3 end1 back3 r4 end1 t2 end1 t2 r1",
                "end3 r2 end1 t3 end3 r2 back3 end4 r3 end4 r3 back2")) {
            var parts = new ArrayList<PlanStep>();
            for (String token : sample.split(" ")) {
                int split = token.length() - 1;
                parts.add(new PlanStep.Batch(token.substring(0, split), Long.parseLong(token.substring(split))));
            }
            var root = new PlanStep.Sequence(parts);
            var scheduler = new JitGraphScheduler<>(plan(root, recipes), null);
            check(scheduler.periodMetrics().groups() == 0 && scheduler.snapshot().equals(root), sample);
            for (var part : parts) {
                check(scheduler.poll(0).equals(part), "independent row " + part);
                scheduler.retry(1);
            }
        }
    }

    private static void replay(PlanStep root, int grant, boolean restore) {
        var plan = plan(root, RECIPES);
        var scheduler = new JitGraphScheduler<>(plan, null);
        var info = scheduler.periodMetrics();
        check(info.groups() == 1 && info.firstWidth() == 2 && info.firstPeriods() == 256, info.toString());
        var stock = new HashMap<>(Map.of("a", 16L, "b", 0L, "out", 0L));
        int pushes = 0;
        while (!scheduler.finished()) {
            check(++pushes <= 512, "stalled");
            if (restore) scheduler.requestTemplate(Runnable::run);
            var batch = scheduler.poll(pushes, stock::get, stock::get);
            var recipe = RECIPES.get(batch.recipe());
            String input = recipe.slots().get(0).key();
            long allowed = scheduler.limit(Math.min(batch.runs(), stock.get(input)), stock::get);
            long actual = Math.min(grant, allowed);
            check(actual > 0 && stock.merge(input, -actual, Long::sum) >= 0, "unfunded input");
            recipe.outputs().forEach((key, amount) -> stock.merge(key, amount * actual, Long::sum));
            scheduler.accepted(actual);
            if (restore) scheduler = new JitGraphScheduler<>(plan, scheduler.snapshot());
        }
        if (grant == 16) check(pushes == 32, "dispatch count " + pushes);
        if (!restore) check(scheduler.periodMetrics().dispatches() == pushes, "dispatch metric");
        check(stock.equals(Map.of("a", 16L, "b", 0L, "out", 256L)), "balance " + stock);
    }

    private static void suffix() {
        // A serial save consumed just R. The first G must survive separately.
        var cursor = new PlanCursor(new PlanStep.Repeat(pairs(64), 4));
        cursor.dispatched(1);
        var pending = cursor.remainingSteps();
        var scheduler = scheduler(pending);
        check(scheduler.periodMetrics().firstPeriods() == 255, "fragmented loop following partial turn");
        check(scheduler.poll(0).equals(G), "lost partial turn");
        check(PlanCountComputation.of(scheduler.snapshot()).equals(PlanCountComputation.of(pending)), "suffix counts");
        scheduler.accepted(1);
        check(scheduler.poll(1).runs() == 255, "failed to recover suffix");

        var edge = new ArrayList<PlanStep>();
        edge.add(new PlanStep.Batch("g", 7));
        edge.addAll(pairs(90).children());
        edge.add(new PlanStep.Batch("r", 5));
        var framed = new PlanStep.Sequence(edge);
        scheduler = scheduler(framed);
        check(scheduler.periodMetrics().firstPeriods() == 90, "head and tail");
        check(PlanCountComputation.of(scheduler.snapshot()).equals(PlanCountComputation.of(framed)), "edge counts");
        var outer = new PlanStep.Repeat(framed, 8);
        scheduler = scheduler(outer);
        check(scheduler.periodMetrics().groups() == 0 && scheduler.poll(0).runs() == 7, "partial body multiplied");
        var unequal = new PlanStep.Repeat(new PlanStep.Sequence(List.of(R, G, new PlanStep.Batch("r", 2), G)), 5);
        check(scheduler(unequal).periodMetrics().firstWidth() == 4, "batch count ignored");
    }

    private static void boundaries() {
        var root = new PlanStep.Repeat(pairs(2), Long.MAX_VALUE);
        var scheduler = scheduler(root);
        check(scheduler.periodMetrics().reason().equals("COUNT_OVERFLOW"), "unsafe multiplication");
        check(scheduler.poll(0).equals(R), "cursor on overflow");
        scheduler.accepted(1);
        check(PlanCountComputation.of(scheduler.snapshot()).get("r").equals(
                BigInteger.valueOf(Long.MAX_VALUE).shiftLeft(1).subtract(BigInteger.ONE)), "truncated count");

        PlanStep dag = pairs(1);
        for (int i = 0; i < 120; i++) dag = new PlanStep.Sequence(List.of(dag, dag));
        scheduler = scheduler(dag);
        check(scheduler.periodMetrics().reason().equals("SHARED_SEQUENCE"), "DAG unfolded");
        check(scheduler.poll(0).equals(R), "DAG cursor");
        scheduler.accepted(1);
        check(PlanCountComputation.of(scheduler.snapshot()).get("g").equals(BigInteger.ONE.shiftLeft(120)), "DAG count");

        var order = new PlanStep.Repeat(pairs(64), 4);
        scheduler = new JitGraphScheduler<>(plan(order, RECIPES), null, true);
        check(scheduler.periodMetrics().reason().equals("SERIAL_ONLY") && scheduler.poll(0).equals(R), "serial");
        var variants = new HashMap<>(RECIPES);
        variants.put("r", new GraphRecipe<>("r", "config", List.of(new GraphRecipe.Slot<>("a", 1, 0, true)),
                Map.of("b", 1L)));
        scheduler = new JitGraphScheduler<>(plan(order, variants), null);
        check(scheduler.periodMetrics().reason().equals("CONFIGURATION") && scheduler.poll(0).equals(R), "configuration");
        var outputs = new HashMap<String, Long>();
        for (int i = 0; i < 512; i++) outputs.put("out" + i, 1L);
        variants.put("r", new GraphRecipe<>("r", "wide", RECIPES.get("r").slots(), outputs));
        scheduler = new JitGraphScheduler<>(plan(order, variants), null);
        check(scheduler.periodMetrics().reason().equals("UNSUPPORTED_PERIOD"), "port limit");
        check(scheduler(new PlanStep.Repeat(pairs(32769), 2)).periodMetrics().reason().equals("SCAN_LIMIT"), "scan limit");
    }

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
}
