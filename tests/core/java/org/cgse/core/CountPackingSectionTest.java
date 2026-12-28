// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.Arrays;
import java.util.Random;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/** Targeted regression for the optional fixed-cardinality production frontier. */
public final class CountPackingSectionTest {
    private static final long LIMIT = 4_000_000;
    private static final long MEMORY = 8L << 20;
    private static void check(boolean condition, String why) {
        if (!condition) throw new AssertionError(why);
    }

    private record Order(long[][] use, long[] stock, long[] yield, int count, long wanted, double[] prices) {
        Order target(long amount) { return new Order(use, stock, yield, count, amount, prices); }

        CountPackingSection open(PlanningBudget b) {
            return CountPackingSection.create(use, stock, yield, wanted, count, prices, b, b.remainingWork());
        }

        // Check the physical stock and the output directly, without trusting a
        // rank, terminal mask, normalized capacity, or population permutation.
        long produce(boolean[] chosen) {
            long made = 0;
            int seats = 0;
            long[] free = stock.clone();
            for (int j = 0; j < chosen.length; j++) if (chosen[j]) {
                seats++;
                for (int r = 0; r < stock.length; r++) {
                    free[r] = Math.subtractExact(free[r], use[r][j]);
                    if (free[r] < 0) return -1;
                }
                made = Math.addExact(made, yield[j]);
            }
            return seats == count ? made : -1;
        }

        long bruteForce() {
            int n = yield.length;
            check(n < 16, "test-only exhaustive mask");
            long best = -1;
            var chosen = new boolean[n];
            for (int mask = 1; mask < (1 << n); mask++) if (Integer.bitCount(mask) == count) {
                for (int i = 0; i < n; i++) chosen[i] = (mask & (1 << i)) != 0;
                best = Math.max(best, produce(chosen));
            }
            return best;
        }
    }

    private static Order generate(int n, int m, long scale, Random rng) {
        int seats = n / 2;
        long[][] a = new long[m][n];
        long[] stock = new long[m], goods = new long[n];
        double[] z = new double[m + 2];
        for (int r = 0; r < m; r++) {
            for (int i = 0; i < n; i++) {
                a[r][i] = scale * (rng == null ? 1 : rng.nextInt(16));
                stock[r] += a[r][i];
            }
            stock[r] = (stock[r] + 1) / 2;
            z[r] = 1. / (m * scale);
        }
        for (int j = 0; j < n; j++) goods[j] = scale * (rng == null ? 1 : 1 + rng.nextInt(16));
        z[m] = 1. / scale;
        return new Order(a, stock, goods, seats, seats * scale, z);
    }

    private record Receipt(long work, long bytes, int calls, String delivered) {}
    private static Receipt run(Order o, long work, ExecutorService worker) throws Exception {
        var b = new PlanningBudget(0, work, MEMORY, () -> false, System::nanoTime);
        int calls = 0;
        String delivered = "";
        double[] prices = o.prices.clone();
        try (var stage = o.open(b)) {
            if (stage != null) {
                while (true) {
                    long before = b.searchWork();
                    long remaining = b.remainingWork();
                    boolean done = worker != null && (calls & 1) != 0
                            ? worker.submit(() -> stage.advance(remaining)).get() : stage.advance(remaining);
                    calls++;
                    check(b.searchWork() <= work && b.searchWork() - before <= CountPortfolioPolicy.MIN_QUANTUM,
                            "local or atomic budget overrun");
                    if (done) break;
                    check(b.searchWork() > before && stage.result() == null, "spinning or early delivery");
                }
                var pick = stage.result();
                if (pick != null) {
                    check(o.produce(pick) >= o.wanted, "fabricated delivery");
                    delivered = Arrays.toString(pick);
                }
                long spent = b.searchWork();
                check(stage.advance(0) && stage.result() == pick && b.searchWork() == spent, "reopened trial");
            }
        }
        check(Arrays.equals(prices, o.prices), "borrowed prices mutated");
        check(b.reservedBytes() == 0, "section retained storage");
        return new Receipt(b.searchWork(), b.peakBytes(), calls, delivered);
    }

    private static void interrupted(Order o) {
        var b = new PlanningBudget(0, LIMIT, MEMORY, () -> false, System::nanoTime);
        b.reserve(MEMORY - 1024);
        try (var stage = o.open(b)) {
            check(stage == null && b.reservedBytes() == MEMORY - 1024, "pressure admission");
        } finally {
            b.release(MEMORY - 1024);
        }
        try (var stage = o.open(b)) {
            check(stage != null && !stage.advance(LIMIT), "expected an active frontier");
            b.cancel();
            try {
                stage.advance(LIMIT);
                throw new AssertionError("cancel ignored");
            } catch (CancellationException expected) {
                check(stage.result() == null, "interrupted result");
            }
        }
        check(b.reservedBytes() == 0, "cancellation leaked");
    }

    // A price suggests a count, never a requirement. The entire order is
    // executable even if that individual slice of the model is empty.
    private static void otherCounts() throws Exception {
        var quick = generate(512, 1, 1, null);
        Arrays.fill(quick.use[0], 256, 512, 2);
        Arrays.fill(quick.yield, 2);
        check(!run(quick.target(511), 7_000, null).delivered.isEmpty(), "charged an unused price fit");
        for (long scale : new long[]{1, 1L << 31}) {
            Order order = generate(128, 1, scale, null);
            for (int cheap : new int[]{32, 120}) {
                long lo = cheap == 32 ? 0 : 2;
                Arrays.fill(order.use[0], 0, cheap, lo * scale);
                Arrays.fill(order.use[0], cheap, 128, (lo + 3) * scale);
                int count = order.count;
                long floor = (count * lo + 3L * Math.max(0, count - cheap)) * scale;
                order.stock[0] = floor - scale;
                var blocked = order.target((count - 1) * scale);
                long ledger = 0;
                for (int i = 0; i < count - 1; i++) ledger += order.use[0][i];
                check(ledger <= order.stock[0], "no feasible alternative count");
                var receipt = run(blocked, LIMIT, null);
                check(receipt.delivered.isEmpty() && receipt.calls == 1, "ignored cardinality floor");
                order.stock[0] = floor;
                check(!run(order, LIMIT, null).delivered.isEmpty(), "rejected equality at floor");
            }
        }
    }

    private static int cancelOnDebit(Order order, int stop) {
        var probes = new AtomicInteger();
        var budget = new PlanningBudget(0, LIMIT, MEMORY, () -> probes.incrementAndGet() == stop, System::nanoTime);
        try (var section = order.open(budget)) {
            try {
                while (!section.advance(budget.remainingWork())) {}
                check(stop < 0 && section.result() != null, "expected cancellation on final debit");
            } catch (CancellationException e) {
                check(stop > 0 && section.result() == null, "unpaid result escaped");
            }
        }
        check(budget.reservedBytes() == 0, "last debit leak");
        return probes.get();
    }

    public static void main(String[] args) throws Exception {
        otherCounts();
        Order sample = generate(72, 9, 1, null);
        cancelOnDebit(sample, cancelOnDebit(sample, -1));
        var worker = Executors.newSingleThreadExecutor();
        try {
            Order exact = generate(72, 9, 1L << 31, null);
            var first = run(exact, LIMIT, null);
            check(!first.delivered.isEmpty() && first.calls > 2, "uniform stock could not be consumed");
            check(first.equals(run(exact, LIMIT, worker)), "worker changed integer or physical result");
            for (long cap : new long[]{1, 4096, CountPackingSection.setup(72, 9) - 1,
                    CountPackingSection.setup(72, 9), first.work / 2, first.work - 1, first.work, first.work + 1}) {
                check(run(exact, cap, null).equals(run(exact, cap, worker)), "budget edge drift");
            }
            for (double bad : new double[]{0., -1., Double.NaN, Double.POSITIVE_INFINITY}) {
                exact.prices[0] = bad;
                check(run(exact, LIMIT, null).delivered.isEmpty(), "invalid pricing");
            }
            interrupted(generate(512, 32, 1, null));
            int seen = 0, found = 0;
            for (long unit : new long[]{1L, 1L << 29}) {
                Random rng = new Random(0x639dad3aL);
                for (int i = 0; i < 32; i++) {
                    var o = generate(10, 4, unit, rng);
                    long opt = o.bruteForce();
                    if (opt <= 0) continue;
                    seen++;
                    if (!run(o.target(opt), LIMIT, null).delivered.isEmpty()) found++;
                    check(run(o.target(opt + 1), LIMIT, null).delivered.isEmpty(), "exceeded exhaustive optimum");
                }
            }
            check(found > 0, "did not exercise a constrained positive");
            System.out.println("Physical and exhaustive checks " + found + "/" + seen
                    + ", no above-optimum deliveries, uniform calls " + first.calls + ", work " + first.work);
        } finally {
            worker.shutdownNow();
        }
    }
}
