// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;
import java.util.concurrent.CancellationException;

/** Real single-unit turns must cover the cache key, donors and optional writes. */
public final class CountCatalogTurnTest {
    private enum Use { WRITE, TRANSLATE, DECLINE, LOOKUP }
    private static final Map<String, Long> STOCK = Map.of("ore0", 38L, "m", 4L);
    private record Sample(long search, long compile, long access, long writes, long service, long peak) {}

    public static void main(String[] args) {
        interruptedPublication();
        for (Use use : Use.values()) {
            var direct = run(use, false, false);
            var sliced = run(use, true, false);
            check(sliced.equals(direct), "Different sliced ledger " + use + " " + direct + " " + sliced);
            run(use, true, true);
        }
    }

    private static void interruptedPublication() {
        var b = budget(true);
        var graph = new GraphCompiler<>(CountCatalogRemapTest.recipes());
        try (var model = RecipeCountModel.forBounds(graph, "target0", 1, STOCK, Map.of(), Set.of(), Set.of(), b)) {
            long initial = b.reservedBytes(), work = b.threadTicks(), pressure = b.availableBytes();
            b.reserve(pressure);
            try {
                check(CountCatalog.snapshot(model, model.incidences, b) == null && b.cachePreparationWork() == 0,
                        "Writer evicted a live model");
            } finally { b.release(pressure); }
            try (var copy = new CountCatalog.Publication<>(model, model.incidences, b)) {
                check(!CountFrontierChecks.visit(b, 1, copy::step) && copy.result() == null, "Partial writer escaped");
                int spare = Math.toIntExact(b.remainingCachePreparationTicks() / PlanningBudget.Operation.SCAN.ticks);
                check(b.tryCacheScan(spare) && copy.step() && copy.result() == null, "Exhausted writer completed");
            }
            check(b.reservedBytes() == initial && b.threadTicks() == work, "Writer altered order accounts");
        }
        check(b.reservedBytes() == 0, "Interrupted writer leaked");
    }

    private static Sample run(Use use, boolean sliced, boolean cancel) {
        var recipes = CountCatalogRemapTest.recipes();
        var graph = new GraphCompiler<>(recipes);
        var seeds = new LinkedHashMap<String, Long>();
        if (use == Use.LOOKUP) for (int i = 0; i < 128; i++) seeds.put("g"+i, 1L);
        for (int i = 0; i < (use == Use.WRITE ? 1 : 2); i++) {
            var b = budget(true);
            try (var warm = RecipeCountModel.forBounds(graph, "target0", 1, Map.of(), seeds, Set.of(), Set.of(), b)) {
                check(warm != null, "Missing warmup");
            }
            check(b.reservedBytes() == 0, "Warmup leak");
        }
        String target = use == Use.TRANSLATE ? "target1" : "target0";
        var omit = new LinkedHashSet<String>();
        if (use == Use.DECLINE) for (int i = 1; i < 48; i++) omit.add("source"+i);
        var b = budget(use == Use.WRITE);
        long misses = graph.cacheMetrics().caches().get("count_closure").misses();
        long max = 0, visits = 0;
        try (var cursor = new CountModelCompilation<>(graph, target, 5, STOCK, seeds, Set.of(), omit, false, false, b)) {
            for (;;) {
                long before = b.serviceTicks();
                boolean done = sliced ? CountFrontierChecks.visit(b, 1, cursor::step) : cursor.step();
                max = Math.max(max, b.serviceTicks() - before);
                check(++visits < 100_000, "Stalled lookup");
                if (done) break;
                if (cancel && switch (use) {
                    case LOOKUP -> b.cacheAccessWork() > 2;
                    // The catalog and closure now share the ordered digest.
                    // Stop after the closure miss while no rows are built.
                    case DECLINE -> b.searchWork() == 0 && graph.cacheMetrics().caches().get("count_closure").misses() > misses;
                    case TRANSLATE -> b.searchWork() >= 30;
                    case WRITE -> b.cachePreparationWork() > 0;
                }) {
                    b.cancel();
                    try {
                        cursor.step();
                        throw new AssertionError("Cancelled publication continued");
                    } catch (CancellationException expected) { break; }
                }
            }
            if (sliced && !cancel) System.out.println(use + " visits=" + visits + " peak=" + (double) max / PlanningBudget.WORK_SCALE +
                    " search=" + b.searchWork() + " compile=" + b.compilationWork() + " cache=" + b.cacheWork());
            if (sliced && !cancel) check(max < 2L * PlanningBudget.WORK_SCALE, "Unsplit " + use + " " + max);
            if (!cancel) {
                var cold = budget(false);
                try (var actual = cursor.take();
                     var expected = RecipeCountModel.forBounds(new GraphCompiler<>(recipes), target, 5, STOCK, seeds,
                             Set.of(), omit, cold)) {
                    check(actual.constraints.equals(expected.constraints) && actual.rowKeys.equals(expected.rowKeys) &&
                            actual.recipes.equals(expected.recipes) && b.searchWork() <= cold.searchWork(),
                            "Wrong source, coordinates or cost");
                }
                if (use == Use.TRANSLATE) check(graph.cacheMetrics().caches().get("count_overlap").hits() > 0,
                        "Expected paid coordinate translation");
            } else check(b.explicitlyCancelled(), "Could not suspend " + use);
        }
        check(graph.cacheMetrics().caches().get("count_catalog").entries() == (cancel && use == Use.WRITE ? 0 : 1),
                "Lost complete entry or published a partial matrix");
        check(b.reservedBytes() == 0, "Retained scratch " + use);
        return new Sample(b.searchWork(), b.compilationWork(), b.cacheAccessWork(), b.cachePreparationWork(),
                b.serviceTicks(), b.peakBytes());
    }

    private static PlanningBudget budget(boolean write) {
        return new PlanningBudget(0, 100_000, 100_000, write ? 8192 : 0, 8L << 20, () -> false, System::nanoTime);
    }

    private static void check(boolean ok, String message) { if (!ok) throw new AssertionError(message); }
}
