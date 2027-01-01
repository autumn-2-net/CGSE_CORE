// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.TimeUnit;

/** Long-period two-source covers, including the public NEXT refill path. */
public final class NextRefillBatchCountsTest {
    private static final long WORK = 60_000_000;

    public static void main(String[] args) throws Exception {
        finiteOracle();
        wideAndInterrupted();
        for (GraphMode mode : GraphMode.values()) for (boolean reverse : List.of(false, true)) {
            request(mode, reverse, 200, 257, 1, 1, 25_701, 20_001);
            request(mode, reverse, 157, 157, 259, 259, 1_000_000, 1_000_000);
            request(mode, reverse, 100, 128, 1, 1, 12_801, 10_001);
            request(mode, reverse, 123_456, 234_567, 123_457, 234_568, 23_456_700_001L, 12_345_600_001L);
        }
        System.out.println("NextRefillBatchCountsTest PASS: 4096 covers, wide counts, limits and 16 requests");
    }

    private static PlanningBudget budget(long work) {
        return new PlanningBudget(0, work, work, 8192, 64L << 20, () -> false, System::nanoTime);
    }

    private static GraphRecipe<String> recipe(String id, long input, long output) {
        return new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>("raw", input)), Map.of("G", output));
    }

    private static void finiteOracle() {
        var random = new Random(20261213);
        for (int i = 0; i < 2048; i++) {
            long ao = 33 + random.nextInt(500), bo = 33 + random.nextInt(500);
            long ai = 1 + random.nextInt(500), bi = 1 + random.nextInt(500);
            if (i % 3 == 0) { ai = ao; bi = bo; }
            if (i % 3 == 1) bi = (ai * bo + ao - 1) / ao;
            long need = 1 + random.nextInt(200_000);
            // Enumerate B to the full all-B cover, without a period bound.
            // Ties minimize the less efficient source, then the larger batch.
            boolean aFirst = ai * bo < bi * ao || ai * bo == bi * ao && ao <= bo;
            long best = Long.MAX_VALUE, ax = 0, by = 0;
            for (long y = 0; y <= (need + bo - 1) / bo; y++) {
                long x = Math.max(0, (need - bo * y + ao - 1) / ao);
                long cost = ai * x + bi * y;
                if (cost < best || cost == best && !aFirst && x < ax) {
                    best = cost; ax = x; by = y;
                }
            }
            var a = recipe("A", ai, ao); var b = recipe("B", bi, bo);
            for (boolean reverse : List.of(false, true)) {
                var pair = new RefillPairCounts.Choice<>("G", reverse ? b : a, reverse ? a : b);
                var counts = new RefillBatchCounts<>(pair, BigInteger.valueOf(need), budget(512));
                while (!counts.step()) {}
                if (!BigInteger.valueOf(reverse ? by : ax).equals(counts.firstCount()) ||
                        !BigInteger.valueOf(reverse ? ax : by).equals(counts.secondCount()))
                    throw new AssertionError("Mismatch at " + i + " reversed=" + reverse + " expected A=" + ax + " B=" + by);
            }
        }
    }

    private static void wideAndInterrupted() {
        // Consecutive Fibonacci outputs force many Euclidean reductions.
        // Equal rates give a lower bound of exactly need. Coprimality makes
        // the chosen B count the smallest nonnegative one attaining it.
        long a = 4_660_046_610_375_530_309L, b = 7_540_113_804_746_346_429L;
        var pair = new RefillPairCounts.Choice<>("G", recipe("A", a, a), recipe("B", b, b));
        var x = BigInteger.ONE.shiftLeft(256); var y = BigInteger.valueOf(a - 2);
        var need = x.multiply(BigInteger.valueOf(a)).add(y.multiply(BigInteger.valueOf(b)));
        var counts = new RefillBatchCounts<>(pair, need, budget(512));
        while (!counts.step()) {}
        if (!x.equals(counts.firstCount()) || !y.equals(counts.secondCount())) throw new AssertionError("Wide cover");

        for (boolean cancel : List.of(false, true)) {
            var budget = budget(cancel ? WORK : 32);
            try (var work = RefillPairCounts.sameInput(pair, need, budget)) {
                if (work.step() || work.summary() != null) throw new AssertionError("Expected an unfinished reduction");
                if (cancel) budget.cancel();
                try {
                    while (!work.step()) {
                        if (cancel) throw new AssertionError("Ignored cancellation");
                        if (work.summary() != null || work.word() != null)
                            throw new AssertionError("Published before executing the cover");
                    }
                    throw new AssertionError("Ignored interruption");
                }
                catch (CancellationException ex) { if (!cancel) throw ex; }
                catch (PlanningBudget.Exhausted ex) {
                    if (cancel || ex.limit() != PlanningStatus.Stop.SEARCH_LIMIT) throw ex;
                }
                if (work.summary() != null || work.word() != null) throw new AssertionError("Published partial cover");
            }
            if (budget.reservedBytes() != 0) throw new AssertionError("Interrupted pair leaked");
        }
    }

    private static void request(GraphMode mode, boolean reverse, long ai, long ao, long bi, long bo,
                                long count, long raw) throws Exception {
        var a = recipe("A", ai, ao); var b = recipe("B", bi, bo);
        var compiler = new GraphCompiler<>(reverse ? List.of(b, a) : List.of(a, b));
        var budget = budget(WORK);
        var request = new RequestPlanningWork<>(compiler, "G", count, Map.of(), Set.of(), null, false, false,
                "REPORT_MISSING_ITEMS", CatalystPolicy.STOCK, true, false, budget, () -> false,
                report -> { throw new AssertionError("Unexpected fallback " + report); }).graphMode(mode);
        try (var scheduler = new PlanningScheduler(1, 2, 4096, 2_000_000)) {
            var plan = scheduler.submit(request, budget).get(20, TimeUnit.SECONDS);
            if (!plan.missing().equals(Map.of("raw", raw)) ||
                    !(mode == GraphMode.FULL ? plan.status().plan() == PlanningStatus.Plan.REFILL : plan.status().conditionalPreview()))
                throw new AssertionError(mode + " " + count + " got " + plan.status() + " " + plan.missing());
            var times = plan.patternTimes();
            long x = times.getOrDefault("A", 0L), y = times.getOrDefault("B", 0L);
            if (ai * x + bi * y != raw || ao * x + bo * y < count) throw new AssertionError("Unfunded cover " + times);
            var funded = new GraphPlan<>("G", count, false, plan.steps(), plan.recipes(), plan.initialExact(),
                    plan.seeds(), Map.of(), PlanningStatus.funded(), 0, 0);
            PlanVerifier.verify(funded);
            PlanVerifier.verifyRuntimeInventory(funded);
        } finally { request.close(); }
        if (budget.reservedBytes() != 0) throw new AssertionError("Request leaked");
    }
}
