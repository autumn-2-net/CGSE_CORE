// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;

/** Independent enumeration, original-coordinate replay and retained-search contracts. */
public final class CountSubsetClosestTest {
    public static void main(String[] args) {
        finiteOracles();
        retainedWitness();
        competingSearches();
        refusalAndLimits();
        System.out.println("Closest subset checks passed");
    }

    private static PlanningBudget budget(long work, long bytes, AtomicBoolean stop) {
        return new PlanningBudget(0, work, work, 0, bytes, stop::get, () -> 0L);
    }

    private static long sum(long[] weights, long mask) {
        long total = 0;
        for (int i = 0; i < weights.length; i++)
            if ((mask & (1L << i)) != 0) total = Math.addExact(total, weights[i]);
        return total;
    }

    private static void finiteOracles() {
        var random = new Random(209611);
        int hits = 0, misses = 0;
        for (int sample = 0; sample < 96; sample++) {
            int n = 2 + sample % 11;
            var weights = new long[n];
            for (int i = 0; i < n; i++) weights[i] = random.nextInt(401) - 200;
            if (sample % 3 == 0) weights[0] = 0;
            if (sample % 5 == 0) weights[1] = -weights[0];
            if (sample % 7 == 0) Arrays.fill(weights, 7);
            var possible = new HashSet<Long>();
            for (long mask = 0; mask < 1L << n; mask++) possible.add(sum(weights, mask));
            long planted = sum(weights, random.nextLong(1L << n));
            for (long target : new long[]{planted, planted + 1, sum(weights, -1) - planted}) {
                var budget = budget(1_000_000, 1L << 20, new AtomicBoolean());
                try (var search = CountSubsetClosest.create(weights, target, budget)) {
                    while (!search.step()) {}
                    long mask = search.candidate();
                    if (mask >= 0) {
                        check(mask < 1L << n && sum(weights, mask) == target, "Invalid subset");
                        hits++;
                    } else misses++;
                    check((mask >= 0) == possible.contains(target), "Small oracle mismatch " + sample);
                }
                check(budget.reservedBytes() == 0, "Leaked small workspace");
            }
        }
        check(hits > 0 && misses > 0, "Missing oracle coverage");
    }

    private static void retainedWitness() {
        var random = new Random(769321);
        int n = 40;
        var lower = new BigInteger[n];
        var upper = new BigInteger[n];
        var forward = new LinkedHashMap<Integer, BigInteger>();
        var reverse = new LinkedHashMap<Integer, BigInteger>();
        BigInteger target = BigInteger.ZERO;
        for (int i = 0; i < n; i++) {
            lower[i] = BigInteger.ONE.shiftLeft(95 + i % 7).negate().add(BigInteger.valueOf(i));
            upper[i] = lower[i].add(BigInteger.ONE);
            long weight = random.nextLong(1L << 39, 1L << 40);
            BigInteger w = BigInteger.valueOf(i % 3 == 0 ? -weight : weight);
            forward.put(i, w);
            reverse.put(i, w.negate());
            target = target.add(w.multiply(random.nextBoolean() ? lower[i] : upper[i]));
        }
        var rows = List.of(new ExactLinearProgram.Constraint(reverse, target.negate()),
                new ExactLinearProgram.Constraint(forward, target));
        long[] weights = new long[n];
        var offset = BigInteger.ZERO;
        for (int i = 0; i < n; i++) {
            weights[i] = forward.get(i).longValueExact();
            offset = offset.add(lower[i].multiply(forward.get(i)));
        }
        long needed = target.subtract(offset).longValueExact();
        var direct = budget(1_000_000, 1L << 20, new AtomicBoolean());
        try (var closest = CountSubsetClosest.create(weights, needed, direct)) {
            check(closest != null, "Missing translated equation");
            while (!closest.step()) {}
            check(closest.candidate() >= 0 && sum(weights, closest.candidate()) == needed, "Wrong translated closest point");
        }
        check(direct.reservedBytes() == 0, "Closest point retained workspace");
        BigInteger[] first = null;
        long charged = 0;
        for (long slice : new long[]{1_000_000, 127}) {
            var budget = budget(1_000_000, 1L << 20, new AtomicBoolean());
            check(CountMeetInMiddle.supports(rows, lower, upper, budget), "Missing finite weighted equation");
            try (var search = new CountMeetInMiddle(rows, lower, upper, budget)) {
                int pauses = CountFrontierChecks.finish(search, budget, slice == 127 ? slice : 0);
                var answer = search.counts();
                check(answer != null && !search.infeasible(), "Missing signed, shifted witness");

                BigInteger actual = BigInteger.ZERO;
                for (int i = 0; i < n; i++) {
                    check(lower[i].equals(answer[i]) || upper[i].equals(answer[i]), "Invalid coordinate");
                    actual = actual.add(answer[i].multiply(forward.get(i)));
                }
                check(target.equals(actual), "Restored equation mismatch");
                if (first != null) {
                    check(pauses > 0 && Arrays.equals(answer, first), "Slice changed the witness");
                    check(charged == budget.searchWork(), "Slice changed work");
                }
                first = answer;
                charged = budget.searchWork();
            }
            check(budget.reservedBytes() == 0, "Leaked retained workspace");
        }
    }

    private static void competingSearches() {
        var low = new BigInteger[44];
        var high = new BigInteger[44];
        Arrays.fill(low, BigInteger.ZERO);
        Arrays.fill(high, BigInteger.ONE);
        for (boolean feasible : new boolean[]{true, false}) {
            var random = new Random(781109);
            var forward = new LinkedHashMap<Integer, BigInteger>();
            var reverse = new LinkedHashMap<Integer, BigInteger>();
            long unit = (1L << 34) + 1;
            // In the negative case any sum within two of 22 * unit must
            // use 22 terms, and the exceptional term changes it only by 2.
            long target = feasible ? 0 : 22 * unit + 1;
            for (int i = 0; i < low.length; i++) {
                long a = feasible ? random.nextLong(1L << 39, 1L << 40) : unit + (i == 0 ? 2 : 0);
                forward.put(i, BigInteger.valueOf(a));
                reverse.put(i, BigInteger.valueOf(-a));
                if (feasible && random.nextBoolean()) target += a;
            }
            var rows = List.of(new ExactLinearProgram.Constraint(forward, BigInteger.valueOf(target)),
                    new ExactLinearProgram.Constraint(reverse, BigInteger.valueOf(-target)));
            for (long work : feasible ? new long[]{4_000_000, 60_000_000} : new long[]{60_000_000}) {
                for (int mb : feasible ? new int[]{64} : new int[]{8, 64}) {
                    var budget = budget(work, (long) mb << 20, new AtomicBoolean());
                    try (var matcher = new CountMeetInMiddle(rows, low, high, budget)) {
                        while (!matcher.step()) {}
                        boolean exact = !feasible && mb == 64;
                        check(matcher.infeasible() == exact, "Wrong scope for a failed candidate or full table");
                            var answer = matcher.counts();
                        if (feasible) {
                            check(answer != null, "Larger budget displaced an executable candidate");
                            BigInteger actual = BigInteger.ZERO;
                            for (int i = 0; i < answer.length; i++) {
                                check(answer[i].equals(low[i]) || answer[i].equals(high[i]), "Outside binary domain");
                                actual = actual.add(forward.get(i).multiply(answer[i]));
                            }
                            check(actual.equals(BigInteger.valueOf(target)), "Invalid wide candidate");
                        } else {
                            check(answer == null, "One exceptional term cannot change the sum by one");
                        }

                    }
                    check(budget.reservedBytes() == 0, "Competing search workspace leaked");
                }
            }
        }
    }

    private static void refusalAndLimits() {
        var stop = new AtomicBoolean();
        var weights = new long[]{-5, 3, 7, 9, 11, 13};
        var low = budget(1_000, CountSubsetClosest.bytes(weights.length) - 1, stop);
        check(CountSubsetClosest.create(weights, 12, low) == null && low.reservedBytes() == 0, "Memory refusal");
        var initial = new PlanningBudget(0, 1_000, stop::get);
        try (var search = CountSubsetClosest.create(weights, 12, initial)) {
            check(search != null && !search.step() && search.candidate() < 0, "Unexpected initial subset state");
        }
        check(initial.reservedBytes() == 0, "Closing an unfinished search leaked");
        var small = budget(100, 1L << 20, stop);
        try (var search = CountSubsetClosest.create(weights, 12, small)) {
            while (!search.step()) {}
            throw new AssertionError("Work limit ignored");
        } catch (PlanningBudget.Exhausted expected) {
            check(small.reservedBytes() == 0, "Leaked limited workspace");
        }
        var budget = budget(1_000_000, 1L << 20, stop);
        try (var search = CountSubsetClosest.create(weights, 12, budget)) {
            check(search != null, "Missing signed subset search");
            while (!search.step()) {}
            long mask = search.candidate();
            check(mask >= 0 && mask < (1L << weights.length) && sum(weights, mask) == 12, "Invalid signed subset");
        }
        check(budget.reservedBytes() == 0, "Signed subset leaked");
        for (long weight : new long[]{Long.MIN_VALUE, Long.MAX_VALUE}) {
            try (var search = CountSubsetClosest.create(new long[]{weight, 0}, 0, budget)) {
                check(search.step() && search.candidate() < 0, "Overflow returned a mask");
            }
        }
        try (var search = CountSubsetClosest.create(weights, 12, budget)) {
            check(!search.step(), "Stopped during initialization");
            stop.set(true);
            while (!search.step()) {}
            throw new AssertionError("Cancellation ignored");
        } catch (CancellationException expected) {
            check(budget.reservedBytes() == 0, "Leaked cancelled workspace");
        }
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
