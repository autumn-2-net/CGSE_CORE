// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;
import java.util.concurrent.*;
import java.util.function.BooleanSupplier;

/** Source ranking and route expansion may yield without changing work or producer order. */
public final class GraphSourceSliceTest {
    private static final int UNIT = PlanningBudget.WORK_SCALE;
    private static final int SCAN = PlanningBudget.Operation.SCAN.ticks;

    static <K> GraphSourceRanking.Score score(GraphSourceRanking<K> ranking, K key, GraphRecipe<K> recipe,
                                             boolean byCost, long needed, boolean batches) {
        var scoring = new GraphSourceRanking.Scoring<K>();
        scoring.start(key, recipe, byCost, needed, batches);
        GraphSourceRanking.Score result;
        do { result = scoring.step(ranking); } while (result == null);
        return result;
    }

    private static void check(boolean value, String why) {
        if (!value) throw new AssertionError(why);
    }

    private static PlanningBudget budget() {
        var b = new PlanningBudget(0, 1_000_000, 1_000_000, 0, 16L << 20, () -> false, System::nanoTime);
        b.threadWork();
        return b;
    }

    private static long drive(PlanningBudget b, BooleanSupplier step) {
        return drive(b, step, 0);
    }

    private static long drive(PlanningBudget b, BooleanSupplier step, long grant) {
        var ticket = grant == 0 ? null : new AnytimeQueue.Route(new AnytimeQueue(b).add("source"), null);
        long before = b.threadSearchTicks();
        boolean done;
        do {
            long visit = b.serviceTicks();
            try (var turn = ticket == null ? null : ticket.enter(grant)) {
                done = step.getAsBoolean();
            }
            long cap = grant == 0 ? 2L * UNIT : Math.max(UNIT, grant);
            check(b.serviceTicks() - visit <= cap, "source visit crossed a wide row");
        } while (!done);
        return b.threadSearchTicks() - before;
    }

    private static GraphRecipe<Integer> edge(int from, int to) {
        String id = "r" + to;
        return new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>(from, 1)), Map.of(to, 1L));
    }

    private static void fanout(int n) {
        var all = new ArrayList<GraphRecipe.Slot<Integer>>();
        var recipes = new ArrayList<GraphRecipe<Integer>>();
        recipes.add(edge(0, 1));
        for (int k = 2; k < n + 2; k++) {
            recipes.add(edge(1, k));
            all.add(new GraphRecipe.Slot<>(k, 1));
        }
        var join = new GraphRecipe<>("join", "join", all, Map.of(-1, 1L));
        recipes.add(join);
        var c = new GraphCompiler<>(recipes);
        var stock = Map.of(0, 1L);
        for (int mode = 0; mode < 4; mode++) {
            var b = budget();
            try (var rank = mode == 3 ? GraphSourceRanking.createLocal(c, stock, Set.of(), -1, true, b) :
                    mode == 2 ? GraphSourceRanking.createQuantitative(c, stock, Set.of(), -1, true, b) :
                            GraphSourceRanking.create(c, stock, Set.of(), -1, true, b);
                 var route = new GraphSourceAssignment<>(c, -1, 1, stock, Set.of(), Map.of(), k -> false,
                         Set.of(), Map.of(), Map.of(), true, true, false, b)) {
                // Missing inputs, propagation with 2n wakeups, repricing.
                long grant = mode == 0 ? 0 : mode == 2 ? 7L * UNIT : 1;
                long actual = drive(b, rank::step, grant);
                // Local discovery visits one key and one source per recipe plus every input.
                long recipesVisited = n + 2L;
                long arcs = 2L * n + 1;
                long discover = mode == 3 ? (2 * recipesVisited + arcs) * UNIT : 0;
                check(actual == (13L * n + 13) * SCAN + discover, "ranking revisited work");
                long assigned = drive(b, () -> route.step(rank), grant);
                // One selection and one commit per recipe, score and expand
                // each input, then inspect the one raw material.
                long expected = (2 * recipesVisited + 2 * arcs + 1) * UNIT;
                check(assigned == expected && route.result().isEmpty(), "different route or charge");
                long end = b.threadSearchTicks();
                check(rank.step() && route.step(rank) && b.threadSearchTicks() == end, "billed a finished cursor");
                var value = score(rank, -1, join, true, 1, false);
                check(value.cost() == n && value.depth() == (mode == 3 ? 0 : 2 * n), "local/global label drift");
            }
            check(b.reservedBytes() == 0, "rank or assignment leak");
        }
    }

    private static void wideOutput(int n) {
        var outputs = new LinkedHashMap<Integer, Long>();
        var inputs = new ArrayList<GraphRecipe.Slot<Integer>>();
        for (int k = 0; k < n; k++) {
            outputs.put(k, 1L);
            inputs.add(new GraphRecipe.Slot<>(k, 1));
        }
        var emit = new GraphRecipe<>("all", "all", List.of(), outputs);
        var join = new GraphRecipe<>("join", "join", inputs, Map.of(-1, 1L));
        var c = new GraphCompiler<>(List.of(emit, join));
        var b = budget();
        try (var rank = GraphSourceRanking.create(c, Map.of(), Set.of(), -1, true, b)) {
            check(drive(b, rank::step) == (6L * n + 8) * SCAN, "output or wakeup repeated");
            var result = score(rank, -1, join, true, 1, false);
            check(result.cost() == 0 && result.depth() == n, "output closure incomplete");
        }
        check(b.reservedBytes() == 0, "output leak");
    }

    private static void handoff() throws Exception {
        var recipe = new GraphRecipe<>("mix", "mix", List.of(new GraphRecipe.Slot<>("a", 1),
                new GraphRecipe.Slot<>("a", 2), new GraphRecipe.Slot<>("b", 1)), Map.of("T", 2L));
        var c = new GraphCompiler<>(List.of(recipe));
        var b = budget();
        var worker = Executors.newSingleThreadExecutor();
        try (var rank = GraphSourceRanking.create(c, Map.of("a", 3L), Set.of("b"), "T", true, b)) {
            drive(b, rank::step);
            var scoring = new GraphSourceRanking.Scoring<String>();
            for (boolean batches : List.of(true, false)) {
                scoring.start("T", recipe, true, 5, batches);
                check(scoring.step(rank) == null && scoring.active(), "merged row did not yield");
                var result = worker.submit(() -> scoring.step(rank)).get(5, TimeUnit.SECONDS);
                check(!scoring.active() && result.cost() == (batches ? 3.0 : 0.5), "changed price or lost partial sum");
            }
            scoring.start("T", recipe, true, 1, false);
            check(scoring.step(rank) == null, "expected a partial price");
            b.cancel();
            try { scoring.step(rank); throw new AssertionError("cancelled score completed"); }
            catch (CancellationException expected) { scoring.reset(); }
        } finally { worker.shutdownNow(); }
        check(b.reservedBytes() == 0, "handoff leak");
    }

    private static void detach(boolean hint) {
        var ignored = edge(1, -1);
        var skipped = new GraphRecipe<>("skip", "skip", ignored.slots(), ignored.outputs());
        var wide = new GraphRecipe<>("wide", "wide", List.of(new GraphRecipe.Slot<>(1, 1),
                new GraphRecipe.Slot<>(2, 1), new GraphRecipe.Slot<>(3, 1)), ignored.outputs());
        var cheap = new GraphRecipe<>("cheap", "cheap", ignored.slots(), ignored.outputs());
        var c = new GraphCompiler<>(List.of(ignored, skipped, wide, cheap));
        var stock = Map.of(1, 1L, 2, 1L, 3, 1L);
        var b = budget();
        try (var route = new GraphSourceAssignment<>(c, -1, 1, stock, Set.of(), Map.of(), stock::containsKey,
                Set.of(ignored.id()), Map.of(-1, Set.of("skip")), hint ? Map.of(-1, cheap) : Map.of(),
                true, true, false, b)) {
            try (var rank = GraphSourceRanking.create(c, stock, Set.of(), -1, true, b)) {
                drive(b, rank::step);
                for (int i = 0; i < 3; i++) check(!route.step(rank), "expected an unfinished score");
            }
            // The view dropped its ranking. The next visit must continue
            // the same eligible source with no reference to its old labels.
            drive(b, () -> route.step(null));
            check(route.result().equals(Map.of(-1, hint ? 2 : 1)), "detachment changed eligible ordinal");
        }
        check(b.reservedBytes() == 0, "detached ranking leak");
    }

    public static void main(String[] args) throws Exception {
        for (int n : new int[]{1, 33, 1024}) {
            fanout(n);
            wideOutput(n);
        }
        handoff();
        detach(false);
        detach(true);
    }
}
