// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.Arrays;
import java.util.SplittableRandom;
import java.util.concurrent.CancellationException;
import java.util.concurrent.Executors;

/** Dense fractional face, odd resource capacities and one change outside the face. */
public final class CountPackingExchangeIndexTest {
    private static final long CAP = 7_000_000, MEMORY = 16L << 20;
    private enum Mode { LOCAL, MIGRATE, PRESSURE, CANCEL, SHORT }
    private record Costs(long paid, long peak, int calls) {}

    private static void check(boolean test, String message) {
        if (!test) throw new AssertionError(message);
    }

    private static Costs run(int n, int m, long unit, Mode mode, boolean feasible) throws Exception {
        var rng = new SplittableRandom(0x300ACE5L + n);
        var a = new long[m][n + 1];
        long[] stock = new long[m], value = new long[n + 1], different = new long[(n + 64) / 64];
        int[] order = new int[n + 1];
        double[] cost = new double[n + 1], price = new double[m], x = new double[n + 1];
        Arrays.fill(price, 1.);
        Arrays.fill(x, 0, n, .5);
        long optimum = 0;
        for (int r = 0; r < m; r++) {
            long sum = 0;
            for (int i = 0; i < n; i++) sum += a[r][i] = 2L * rng.nextInt(1, 66);
            if (sum % 4 == 0) { a[r][0] += 2; sum += 2; }
            stock[r] = sum / 2 * unit;
            optimum += stock[r];
            for (int i = 0; i < n; i++) {
                a[r][i] *= unit;
                value[i] += a[r][i];
            }
            a[r][n] = 200 * unit;
            cost[n] += a[r][n];
            check(a[r][n] <= stock[r], "outside singleton");
        }
        value[n] = unit;
        cost[n] -= unit;
        for (int i = 0; i <= n; i++) {
            order[i] = i;
            different[i >>> 6] |= 1L << i;
        }
        // Every selection consumes an even multiple of unit in each row,
        // leaving at least m * unit. Total value never exceeds consumption.
        // The supplied LP half-point reaches optimum, so the heuristic runs.
        // For the companion positive models, leave a wider margin. Their
        // independent integer receipts below witness feasibility directly.
        long wanted = optimum - (feasible ? 8L * m : 1L) * unit;
        var b = new PlanningBudget(0, CAP, MEMORY, () -> false, System::nanoTime);
        var worker = mode == Mode.MIGRATE ? Executors.newSingleThreadExecutor() : null;
        int calls = 0;
        long held = 0, spent = -1;
        try (var q = CountPackingDiagram.create(a, stock, value, wanted, x, price, cost, order, b)) {
            check(q != null, "admission");
            while (!q.advance()) {}
            check(q.reopen(different, order), "declined transfer");
            if (mode == Mode.PRESSURE) {
                held = MEMORY - b.reservedBytes() - 1;
                check(b.tryReserve(held), "could not hold workspace");
            }
            int search = 0;
            while (true) {
                long before = b.searchWork();
                boolean stop = ++search == 4;
                if (stop && mode == Mode.SHORT) {
                    spent = before;
                    CountPackingChecks.exhaust(b, q::advance);
                    break;
                }
                if (stop && mode == Mode.CANCEL) b.cancel();
                boolean done;
                try {
                    done = worker != null && calls % 2 == 0 ?
                            worker.submit(q::advance).get() : q.advance();
                    check(!stop || mode != Mode.CANCEL, "ignored cancellation");
                } catch (PlanningBudget.Exhausted | java.util.concurrent.ExecutionException stopAtLimit) {
                    check(!feasible && CountPackingChecks.atLimit(stopAtLimit, b) && q.result() == null,
                            "invalid exhaustion");
                    spent = before;
                    break;
                } catch (CancellationException expected) {
                    check(stop && mode == Mode.CANCEL, "spurious cancellation");
                    break;
                }
                long paid = b.searchWork() - before;
                check(paid >= 0 && b.searchWork() <= CAP, "overdraw");
                calls++;
                if (done) break;
                check(paid > 0 && calls < 100_000, "no progress");
            }
            check(search >= 4, "transfer ended before the interruption point");
            boolean[] chosen = q.result();
            if (!feasible) {
                check(chosen == null, "false witness at odd bounds");
            } else {
                check(chosen != null, "missed feasible exchange");
                long total = 0;
                long[] left = stock.clone();
                for (int j = 0; j < chosen.length; j++) if (chosen[j]) {
                    total = Math.addExact(total, value[j]);
                    for (int r = 0; r < m; r++) {
                        left[r] = Math.subtractExact(left[r], a[r][j]);
                        check(left[r] >= 0, "negative material balance");
                    }
                }
                check(total >= wanted && q.advance() && chosen == q.result(), "incomplete delivery");
            }
        } finally {
            if (held > 0) b.release(held);
            if (worker != null) worker.shutdownNow();
        }
        long used = spent < 0 ? b.searchWork() : spent;
        check(b.reservedBytes() == 0 && used <= CAP, "account leak");
        return new Costs(used, b.peakBytes(), calls);
    }

    public static void main(String[] args) throws Exception {
        for (int n : new int[] { 59, 96, 130 }) {
            var hit = run(n, 7, 1, Mode.LOCAL, true);
            check(hit.equals(run(n, 7, 1, Mode.MIGRATE, true)), "delivery drift");
        }
        for (int n : new int[] { 66, 67, 68, 130, 131, 132 }) {
            long unit = n % 2 == 0 ? 1 : 1L << 30;
            var full = run(n, 6, unit, Mode.LOCAL, false);
            check(full.equals(run(n, 6, unit, Mode.MIGRATE, false)), "cross-thread work drift");
            run(n, 6, unit, Mode.CANCEL, false);
            run(n, 6, unit, Mode.PRESSURE, false);
            check(run(n, 6, unit, Mode.SHORT, false).paid < full.paid, "unfunded step");
        }
    }
}
