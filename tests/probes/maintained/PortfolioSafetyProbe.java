// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicInteger;

/** Signed and nonnegative boxes from PortfolioSafetyProbe-a9fe48db41ca. */
public final class PortfolioSafetyProbe {
    private static final long WORK = 3_000_000, MEMORY = 64L << 20;
    private static final int[] answers = new int[3];
    private static int cases, cancelled, stopped;

    private static void run(List<ExactLinearProgram.Constraint> rows, BigInteger[] lo, BigInteger[] hi,
                            boolean possible, PlanningBudget budget, int mode) {
        // QuickSolve is a recipe-count interface. Domain and view searches also support signed offsets.
        if (mode == 2 && Arrays.stream(lo).anyMatch(v -> v.signum() < 0)) return;
        cases++;
        try {
            BigInteger[] x;
            boolean impossible;
            if (mode == 0) {
                try (var models = CountModelViews.create(rows, lo, hi, budget)) {
                    if (models == null) return;
                    models.compileLight();
                    try (var search = new CountViewSearch(models, budget)) {
                        CountFrontierChecks.finish(search, budget, 16_384);
                        x = search.counts();
                        impossible = search.infeasible();
                    }
                }
            } else if (mode == 1) {
                try (var search = new CountDomainSearch(rows, lo, hi, budget)) {
                    while (!search.step()) {}
                    x = search.counts();
                    impossible = search.infeasible();
                }
            } else {
                try (var search = new CountQuickSolve(rows, lo, hi, budget)) {
                    while (!search.step()) {}
                    x = search.counts();
                    impossible = search.infeasible();
                }
            }
            HistoricalCountAssertions.result(rows, lo, hi, x, impossible);
            if (impossible && possible || x != null && !possible)
                throw new AssertionError("Incorrect conclusion mode=" + mode + " case=" + cases +
                        " lower=" + Arrays.toString(lo) + " upper=" + Arrays.toString(hi) + " rows=" + rows);
            if (x != null || impossible) answers[mode]++;
        } catch (PlanningBudget.Exhausted limit) {
            if (limit.limit() != PlanningBudget.Limit.SEARCH_LIMIT &&
                    limit.limit() != PlanningBudget.Limit.MEMORY_LIMIT) throw limit;
            stopped++;
        } catch (CancellationException stop) {
            cancelled++;
        } finally {
            if (budget.reservedBytes() != 0) throw new AssertionError("Leaked box workspace at " + cases);
        }
    }

    private static PlanningBudget budget(long work, long bytes) {
        return new PlanningBudget(0, work, bytes, () -> false, System::nanoTime);
    }

    public static void main(String[] args) {
        var random = new Random(10031831);
        for (int t = 0; t < 1200; t++) {
            int n = 2 + random.nextInt(6);
            var lo = new BigInteger[n];
            var hi = new BigInteger[n];
            for (int i = 0; i < n; i++) {
                lo[i] = BigInteger.valueOf(random.nextInt(7) - (t % 2 == 0 ? 0 : 3));
                hi[i] = lo[i].add(BigInteger.valueOf(random.nextInt(t % 3 == 0 ? 4 : 2)));
            }
            var rows = new ArrayList<ExactLinearProgram.Constraint>();
            for (int j = 0, m = 2 + random.nextInt(18); j < m; j++) {
                var a = new long[n];
                for (int i = 0; i < n; i++) a[i] = random.nextInt(13) - 6;
                rows.add(HistoricalCountAssertions.row(random.nextInt(49) - 24, a));
            }
            boolean possible = HistoricalCountAssertions.possible(rows, lo, hi);
            for (int mode = 0; mode < 3; mode++) run(rows, lo, hi, possible, budget(WORK, MEMORY), mode);
            if (t < 80) for (int mode = 0; mode < 3; mode++) {
                run(rows, lo, hi, possible, budget(1 + t * 7, MEMORY), mode);
                int stop = t * 3 + 1;
                var polls = new AtomicInteger();
                run(rows, lo, hi, possible, new PlanningBudget(0, WORK, MEMORY,
                        () -> polls.incrementAndGet() > stop, System::nanoTime), mode);
                run(rows, lo, hi, possible, budget(WORK, 1 + t * 377), mode);
            }
        }
        int n = 548;
        var lo = new BigInteger[n];
        var hi = new BigInteger[n];
        Arrays.fill(lo, BigInteger.ZERO);
        Arrays.fill(hi, BigInteger.ONE);
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        for (int i = 0; i < n; i++)
            rows.add(new ExactLinearProgram.Constraint(Map.of(i, BigInteger.ONE.negate()), BigInteger.ONE.negate()));
        HistoricalCountAssertions.verify(rows, lo, hi, hi);
        for (int mode = 0; mode < 3; mode++) run(rows, lo, hi, true, budget(WORK, MEMORY), mode);
        if (cancelled == 0 || stopped == 0 || Arrays.stream(answers).anyMatch(x -> x == 0))
            throw new AssertionError("Missing coverage");
        System.out.println("PASS cases=" + cases + " checked=" + Arrays.toString(answers) +
                " cancelled=" + cancelled + " stopped=" + stopped);
    }
}
