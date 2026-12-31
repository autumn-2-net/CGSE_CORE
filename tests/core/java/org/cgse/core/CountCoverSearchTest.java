// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;

/** Exact oracle for the binary covering bound, including arbitrary side rows. */
public final class CountCoverSearchTest {
    private static final BigInteger ONE = BigInteger.ONE;

    public static void main(String[] args) {
        memoAdmission();
        var random = new Random(731481);
        int sat = 0;
        for (int sample = 0; sample < 1200; sample++) {
            int n = 5 + random.nextInt(6);
            BigInteger[] low = new BigInteger[n], high = new BigInteger[n];
            for (int i = 0; i < n; i++) {
                low[i] = BigInteger.valueOf(random.nextInt(7) - 3);
                high[i] = i == n - 1 && sample % 3 == 0 ? low[i] : low[i].add(ONE);
            }
            var rows = new ArrayList<ExactLinearProgram.Constraint>();
            int[] price = new int[n];
            int total = 0;
            for (int i = 0; i < n; i++) {
                price[i] = i == 0 ? 1 : i < 3 ? 1 + random.nextInt(3) : random.nextInt(9);
                if (!low[i].equals(high[i])) total += price[i];
            }
            rows.add(shifted(price, 2 + random.nextInt(total - 2), low));
            // Each demand has a private column and shares column 2,
            // including cases where splitting the cost leaves a remainder.
            for (int g = 0; g < 2; g++) {
                int[] demand = new int[n];
                demand[g] = -1 - random.nextInt(7);
                demand[2] = -1 - random.nextInt(7);
                for (int i = 3; i < n; i++) if (random.nextBoolean()) demand[i] = -random.nextInt(8);
                rows.add(shifted(demand, -1 - random.nextInt(-demand[g] - demand[2]), low));
            }
            for (int r = 0; r < sample % 6; r++) {
                int sign = random.nextBoolean() ? 1 : -1, sum = 0;
                int[] extra = new int[n];
                for (int i = 2; i < n; i++) {
                    extra[i] = sign * random.nextInt(r == 0 ? 2 : 6);
                    if (!low[i].equals(high[i])) sum += Math.abs(extra[i]);
                }
                if (sum > 1) rows.add(shifted(extra, sign * (1 + random.nextInt(sum - 1)), low));
            }
            Collections.shuffle(rows, random);
            boolean expected = enumerate(rows, low, high, low.clone(), 0);
            if (expected) sat++;
            var budget = budget(new AtomicBoolean(), 1_000_000);
            try (var cover = CountCoverSearch.create(rows, low, high, budget)) {
                check(cover != null, "unexpected rejection " + sample);
                while (!cover.step()) check(!cover.infeasible() && cover.counts() == null, "partial result");
                check(cover.infeasible() == !expected && (cover.counts() != null) == expected, "oracle " + sample);
                if (expected) {
                    BigInteger[] x = cover.counts();
                    for (int i = 0; i < n; i++)
                        check(x[i].equals(low[i]) || x[i].equals(high[i]), "domain");
                    check(valid(rows, x), "witness " + sample);
                }
            }
            check(budget.reservedBytes() == 0, "memory leak");
        }
        check(sat > 0 && sat < 1200, "oracle diversity");
        boundary();
        System.out.println("Binary covers: 1200 exhaustive comparisons (" + sat + " feasible), limits and resumption passed");
    }

    private static CountCoverPrice.Solution finish(CountCoverPrice price, long mask, int demand) {
        CountCoverPrice.Solution result;
        do result = price.solve(mask, demand); while (result == null);
        return result;
    }

    private static void memoAdmission() {
        for (boolean write : new boolean[] {false, true}) {
            var budget = new PlanningBudget(0, 256, 256, write ? 4 : 0, 1024L, () -> false, System::nanoTime);
            var price = new CountCoverPrice(new int[] {2, 1}, new int[] {1, 3}, new long[2], 4, budget);
            try {
                var first = finish(price, 3, 2);
                long before = budget.threadTicks(), service = budget.serviceTicks();
                var again = finish(price, 3, 2);
                check(first.cost() == 1 && first.selected() == 1 && first.equals(again), "Changed minimized cover");
                check((before == budget.threadTicks()) == write && (budget.cachePreparationWork() > 0) == write &&
                        budget.cacheAccessWork() > 0 && budget.serviceTicks() > service, "Cover memo mixed accounts");
                long room = budget.availableBytes();
                budget.reserve(room);
                try (var guard = budget.retained((bytes, pressure) -> { throw new AssertionError("Memo reclaimed"); })) {
                    check(finish(price, 2, 1).cost() == 3, "Refused memo lost current solution");
                } finally { budget.release(room); }
            } finally { price.release(); }
            check(budget.reservedBytes() == 0, "Cover memo leaked");
        }
    }

    private static void boundary() {
        var stop = new AtomicBoolean();
        var budget = budget(stop, 2_000_000);
        // A single 64-bit mask must include the sign bit. Force that
        // choice with a global side constraint wider than one word.
        int n = 70;
        BigInteger[] low = new BigInteger[n], high = new BigInteger[n];
        Arrays.fill(low, BigInteger.ZERO);
        Arrays.fill(high, ONE);
        int[] a = new int[n], b = new int[n], side = new int[n], prices = new int[n];
        Arrays.fill(a, 0, 64, -1);
        Arrays.fill(b, 64, n, -1);
        Arrays.fill(side, -1);
        side[63] = -100;
        Arrays.fill(prices, 1);
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        rows.add(shifted(a, -1, low));
        rows.add(shifted(b, -1, low));
        rows.add(shifted(side, -101, low));
        rows.add(shifted(prices, 2, low));
        // Exclude all but the last column of the first group.
        int[] forbid = new int[n];
        Arrays.fill(forbid, 0, 63, 1);
        rows.add(shifted(forbid, 0, low));
        var standard = new PlanningBudget(0, 1_000_000, () -> false);
        try (var cover = CountCoverSearch.create(rows, low, high, standard)) {
            check(cover != null, "64th column skipped");
            while (!cover.step()) {}
            check(cover.counts() != null && cover.counts()[63].equals(ONE) && valid(rows, cover.counts()), "bit 63 missing");
        }
        check(standard.reservedBytes() == 0, "release after solution");
        var proof = new PlanningBudget(0, 1_000_000, () -> false);
        proof.proofJournal(new CountProof.Journal(1L << 20));
        try (var cover = CountCoverSearch.create(rows, low, high, proof)) {
            check(cover == null, "unrecorded cover entered proof export");
        }
        check(proof.reservedBytes() == 0, "proof refusal leaked");
        high[0] = BigInteger.TWO;
        declined(CountCoverSearch.create(rows, low, high, budget), "unsupported domain");
        high[0] = ONE;
        long all = budget.availableBytes();
        check(budget.tryReserve(all), "memory guard");
        declined(CountCoverSearch.create(rows, low, high, budget), "unfunded search");
        budget.release(all);
        var price = new CountCoverPrice(new int[]{Integer.MAX_VALUE}, new int[]{Integer.MAX_VALUE},
                new long[1], Integer.MAX_VALUE, budget);
        check(finish(price, 1L, Integer.MAX_VALUE).cost() == Integer.MAX_VALUE, "max price");
        check(finish(price, 0L, Integer.MAX_VALUE).cost() == 1L << 31, "price sentinel overflow");
        price.release();
        price.release();
        var weights = new int[64];
        Arrays.fill(weights, 1);
        var scarce = new CountCoverPrice(weights, new int[64], new long[64], 0, budget);
        check(finish(scarce, ~1L, 64).cost() == 1, "missing supply should prune immediately");
        check(scarce.solve(-1L, 64) == null, "pricing should pause before reporting an optimum");
        var allSelected = finish(scarce, -1L, 64);
        check(allSelected != null && allSelected.cost() == 0 && allSelected.selected() == -1L, "pricing continuation");
        scarce.release();
        // Numerous paired exclusions force multiple slices, without a
        // large search tree or thousands of separate recipe fixtures.
        rows.remove(rows.size() - 1);
        for (int i = 0; i < 64; i++) {
            int[] pair = new int[n];
            pair[i] = pair[64] = 1;
            rows.add(shifted(pair, 1, low));
        }
        BigInteger[] full = solve(rows, low, high, 500_000);
        check(full != null && valid(rows, full), "full");
        check(Arrays.equals(full, solve(rows, low, high, 1024)), "slice order");
        try (var cover = CountCoverSearch.create(rows, low, high, budget)) {
            check(cover != null && !cover.step(), "missing continuation");
            stop.set(true);
            while (!cover.step()) {}
            throw new AssertionError("cancellation ignored");
        } catch (CancellationException expected) {
            check(budget.reservedBytes() == 0, "cancel leak");
        }
        var tiny = budget(new AtomicBoolean(), 1100);
        try (var cover = CountCoverSearch.create(rows, low, high, tiny)) {
            check(cover != null, "missing budget test");
            while (!cover.step()) {}
            throw new AssertionError("work limit ignored");
        } catch (PlanningBudget.Exhausted expected) {
            check(tiny.reservedBytes() == 0, "exhaustion leak");
        }
    }

    private static void declined(CountCoverSearch search, String message) {
        try (search) {
            while (!search.step()) {}
            check(search.counts() == null && !search.infeasible(), message);
        }
    }

    private static BigInteger[] solve(List<ExactLinearProgram.Constraint> rows, BigInteger[] low, BigInteger[] high, int work) {
        var budget = budget(new AtomicBoolean(), 2_000_000);
        return ContinuationAdmissionTest.solve(rows, low, high, budget, work);
    }

    private static ExactLinearProgram.Constraint shifted(int[] weights, int bound, BigInteger[] low) {
        var terms = new LinkedHashMap<Integer, BigInteger>();
        BigInteger rhs = BigInteger.valueOf(bound);
        for (int i = 0; i < weights.length; i++) if (weights[i] != 0) {
            BigInteger a = BigInteger.valueOf(weights[i]);
            terms.put(i, a);
            rhs = rhs.add(low[i].multiply(a));
        }
        return new ExactLinearProgram.Constraint(terms, rhs);
    }

    private static boolean enumerate(List<ExactLinearProgram.Constraint> rows, BigInteger[] low,
                                     BigInteger[] high, BigInteger[] x, int i) {
        if (i == x.length) return valid(rows, x);
        x[i] = low[i];
        if (enumerate(rows, low, high, x, i + 1)) return true;
        x[i] = high[i];
        return !low[i].equals(high[i]) && enumerate(rows, low, high, x, i + 1);
    }

    private static boolean valid(List<ExactLinearProgram.Constraint> rows, BigInteger[] x) {
        for (var row : rows) {
            BigInteger sum = BigInteger.ZERO;
            for (var term : row.terms().entrySet()) sum = sum.add(term.getValue().multiply(x[term.getKey()]));
            if (sum.compareTo(row.upper()) > 0) return false;
        }
        return true;
    }

    private static PlanningBudget budget(AtomicBoolean stop, int work) {
        return new PlanningBudget(0, work, work, 0, 8L << 20, stop::get, () -> 0L);
    }

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
}
