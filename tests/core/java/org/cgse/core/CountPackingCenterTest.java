// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.Arrays;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

public final class CountPackingCenterTest {
    private static final long WORK = 4_000_000;
    private static final long SPACE = 2L << 20;
    private static void check(boolean ok, String msg) { if (!ok) throw new AssertionError(msg); }

    private record Result(long work, long peak, long preferred, int[] mapping) {}

    // In four disjoint blocks replace each negative column by its
    // complement. Each normalized row then solves b = 16/(1+exp(t)) + weight/t.
    // Its positive score strictly decreases with b, independent of units.
    private static Result separated(ExecutorService helper, boolean scaled, int weight) throws Exception {
        var budget = new PlanningBudget(0, WORK, SPACE, () -> false, System::nanoTime);
        int[] groups = {2, 1, 3, 0};
        long[] b = {2, 7, -1, -11};
        long[] weights = {1, 1, -1, -1};
        long[][] a = new long[4][64];
        for (int i = 0; i < 4; i++) {
            long scale = scaled ? 1L << (i * 13) : 1;
            b[i] *= scale;
            weights[i] *= scale;
            for (int j = i; j < 64; j += 4) a[i][j] = weights[i];
        }
        int[] map = new int[64];
        for (int i = 0; i < map.length; i++) map[i] = i;
        long mask = 0;
        try (var center = CountPackingCenter.create(a, b, 13, new double[4], budget, weight)) {
            check(center != null, "center refused");
            int steps = 0;
            while (!(helper == null || (steps & 1) == 0 ? center.step() : helper.submit(center::step).get())) {
                check(++steps < 1024, "no progress");
            }
            check(center.ready(), "degenerate ordering");
            var first = CountPackingSchedule.ranked(64, 13, budget);
            var other = CountPackingSchedule.ranked(64, 8, budget).interlace();
            for (var window : new CountPackingSchedule.Ranked[] {first, other}) {
                mask = center.arrange(window, map);
                long used = 0;
                for (int i = 0; i < 64; i++) {
                    int rank = window.left(i % 32) ^ (i / 32);
                    int group = groups[rank / 16];
                    int original = map[i];
                    check(original >= 0 && original < 64 && original % 4 == group, "wrong column order");
                    check(((mask >>> i) & 1L) == (group < 2 ? 0 : 1), "wrong complement");
                    used |= 1L << original;
                    for (int r = 0; r < a.length; r++) check(a[r][i] == (r == group ? weights[r] : 0), "unbound row");
                }
                check(used == -1L, "missing original column");
            }
        }
        check(budget.reservedBytes() == 0, "completed center retained memory");
        return new Result(budget.searchWork(), budget.peakBytes(), mask, map);
    }

    // Different slack weights must change *relative* prices. Solve
    // b = n/(1+exp(t)) + w/t independently for the two positive rows.
    // For w=1 roots are in (1.57,1.59), (1.87,1.88). For w=2
    // they reverse to (1.96,1.97), (1.95,1.96). For w=3 the gap grows.
    private static void crossover(int weight) {
        var budget = new PlanningBudget(0, WORK, SPACE, () -> false, System::nanoTime);
        long[][] a = new long[2][64];
        int[] map = new int[64];
        for (int j = 0; j < map.length; j++) {
            map[j] = j;
            a[j < 8 ? 0 : 1][j] = 1;
        }
        try (var center = CountPackingCenter.create(a, new long[]{2, 8}, 7, new double[2], budget, weight)) {
            while (!center.step()) {}
            check(center.ready(), "separate rows declined");
            var window = CountPackingSchedule.ranked(64, 7, budget);
            check(center.arrange(window, map) == 0, "unexpected complement");
            for (int j = 0; j < map.length; j++) {
                int rank = window.left(j % 32) ^ (j / 32);
                check((map[j] < 8) == (weight == 1 ? rank < 8 : rank >= 56), "wrong price crossover");
            }
        }
        check(budget.reservedBytes() == 0, "supplemental center retained memory");
    }

    private static void interrupted(int weight) {
        var cancelled = new AtomicBoolean();
        long[][] a = new long[33][64];
        long[] b = new long[a.length]; Arrays.fill(b, 1L);
        var prices = new double[b.length]; Arrays.fill(prices, 1.0);
        var small = new PlanningBudget(0, WORK, 1, cancelled::get, System::nanoTime);
        check(CountPackingCenter.create(a, b, 16, prices, small, weight) == null, "memory refusal");
        check(small.reservedBytes() == 0, "declined memory");
        for (long work : new long[]{1, 2500, WORK}) {
            var ledger = new PlanningBudget(0, work, SPACE, cancelled::get, System::nanoTime);
            try (var center = CountPackingCenter.create(a, b, 16, prices, ledger, weight)) {
                if (work == WORK) {
                    check(!center.step(), "expected an incremental solve");
                    cancelled.set(true);
                }
                while (!center.step()) {}
                throw new AssertionError("ignored interruption");
            } catch (PlanningBudget.Exhausted ex) {
                check(work < WORK, "unexpected exhaustion");
            } catch (CancellationException ex) {
                check(cancelled.get(), "unexpected cancel");
            }
            check(ledger.reservedBytes() == 0, "interrupted memory");
        }
        var ledger = new PlanningBudget(0, WORK, SPACE, () -> false, System::nanoTime);
        prices[0] = Double.NaN;
        try (var center = CountPackingCenter.create(a, b, 16, prices, ledger, weight)) {
            check(center.step() && !center.ready(), "nonfinite point exported");
        }
        check(ledger.reservedBytes() == 0, "numeric refusal retained memory");
    }

    // The single row forces all bits to one. No finite multiplier attains
    // the limiting Bernoulli distribution, but the ranking must settle.
    private static void forced(int weight) {
        var budget = new PlanningBudget(0, WORK, SPACE, () -> false, System::nanoTime);
        long[][] a = new long[1][64];
        Arrays.fill(a[0], -1);
        int[] map = new int[64]; Arrays.setAll(map, i -> i);
        try (var center = CountPackingCenter.create(a, new long[]{-64}, 8, new double[]{0}, budget, weight)) {
            while (!center.step()) {}
            check(center.ready(), "Diverging price blocked a converged Boolean ordering");
            var window = CountPackingSchedule.ranked(64, 8, budget);
            check(center.arrange(window, map) == -1L, "Forced ordering lost its preferred mask");
        }
        check(budget.reservedBytes() == 0, "Forced center retained memory");
    }

    public static void main(String[] args) throws Exception {
        var worker = Executors.newSingleThreadExecutor();
        try {
            for (int weight = 1; weight <= 3; weight++) {
                crossover(weight);
                forced(weight);
                interrupted(weight);
                for (boolean scaled : new boolean[]{false, true}) {
                    var current = separated(null, scaled, weight);
                    var moved = separated(worker, scaled, weight);
                    check(current.work > 0 && current.work == moved.work && current.peak == moved.peak, "charges changed");
                    check(current.preferred == moved.preferred && Arrays.equals(current.mapping, moved.mapping), "migration order");
                }
            }
        } finally { worker.shutdownNow(); }
    }
}
