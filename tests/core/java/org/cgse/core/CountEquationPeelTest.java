// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;

/** Mixed signs, translated boxes, overdetermined cores and exact replay. */
public final class CountEquationPeelTest {
    private static final int N = 32;
    private static final long WORK = 1_000_000;
    private record Model(List<ExactLinearProgram.Constraint> rows, BigInteger[] low, BigInteger[] high) {}

    public static void main(String[] args) {
        embedded();
        var huge = new BigInteger[] {BigInteger.ZERO, BigInteger.ZERO, BigInteger.ZERO, BigInteger.ZERO};
        var high = new BigInteger[] {BigInteger.ONE, BigInteger.ONE, BigInteger.TWO, BigInteger.ONE.shiftLeft(1600)};
        var free = new Model(List.of(
                new ExactLinearProgram.Constraint(Map.of(0, BigInteger.ONE, 1, BigInteger.ONE), BigInteger.ONE),
                new ExactLinearProgram.Constraint(Map.of(0, BigInteger.ONE.negate(), 1, BigInteger.ONE.negate()), BigInteger.ONE.negate())),
                huge, high);
        verify(free, attempt(free, 16L << 20));
        for (int order = 0; order < 12; order++) {
            Model m = system(order);
            BigInteger[] point = attempt(m, 16L << 20);
            verify(m, point);
            if (order == 0) {
                var budget = budget(256L << 20);
                var result = CountModelReplay.solve("main-counts", m.rows, m.low, m.high, budget, WORK);
                verify(m, result.counts());
                check(!result.infeasible() && budget.reservedBytes() == 0, "Invalid pipeline result");
                // An earlier portfolio arm may win the race above. Exercise
                // the admitted scout on the same reduced system directly.
                var isolated = budget(16L << 20);
                try (var reduction = new CountReduction(m.rows, m.low, m.high, isolated)) {
                    while (!reduction.step()) {}
                try (var search = new CountDiophantine(reduction.rows(), reduction.lower(), reduction.upper(), isolated)) {
                        while (!search.step()) {}
                        verify(m, reduction.expand(search.counts()));
                    }
                }
                check(isolated.reservedBytes() == 0, "Scout retained memory");
            }
        }
        Model m = system(3);
        check(attempt(m, 1) == null, "Ignored storage cap");
        m.rows.add(new ExactLinearProgram.Constraint(Map.of(0, BigInteger.ONE), m.low[0].subtract(BigInteger.ONE)));
        check(attempt(m, 16L << 20) == null, "Ignored remaining inequality");
        m = system(4);
        m.rows.remove(0);
        check(attempt(m, 16L << 20) == null, "Treated a one-sided row as an equality");
        m.rows.clear();
        var a = Map.of(0, BigInteger.TWO, 1, BigInteger.valueOf(-4));
        equation(m.rows, a, BigInteger.ONE);
        check(attempt(m, 16L << 20) == null, "Inexact division yielded a point");
        equation(m.rows, Map.of(0, BigInteger.ONE, 1, BigInteger.ONE), BigInteger.TEN);
        check(attempt(m, 16L << 20) == null, "Reused pivots in an unpeelable core");
        cancellation();
        System.out.println("Equation peel: 12 signed systems, main replay, failed repairs, limits and cancellation passed");
    }

    private static Model system(int order) {
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        var low = new BigInteger[N];
        var high = new BigInteger[N];
        var point = new BigInteger[N];
        var random = new Random(81287L + order);
        for (int i = 0; i < N; i++) {
            low[i] = order == 0 ? BigInteger.ZERO : BigInteger.ONE.shiftLeft(150).multiply(BigInteger.valueOf(i - 16));
            high[i] = low[i].add(BigInteger.valueOf(1_000_000));
            point[i] = low[i].add(BigInteger.valueOf(499500 + random.nextInt(1000)));
        }
        for (int i = 0; i < N; i += 4) {
            // The fourth coordinate is shared with the next equation.
            var terms = new LinkedHashMap<Integer, BigInteger>();
            terms.put(i, BigInteger.valueOf(-101));
            terms.put(i + 1, BigInteger.valueOf(i % 8 == 0 ? 43 : -43));
            terms.put(i + 2, BigInteger.valueOf(37));
            terms.put(i + 3, BigInteger.valueOf(11));
            terms.put((i + N - 1) % N, BigInteger.valueOf(-7));
            equation(rows, terms, sum(terms, point));
        }
        Collections.shuffle(rows, random);
        return new Model(rows, low, high);
    }

    private static void equation(List<ExactLinearProgram.Constraint> rows, Map<Integer, BigInteger> terms, BigInteger rhs) {
        var opposite = new LinkedHashMap<Integer, BigInteger>();
        terms.forEach((i, a) -> opposite.put(i, a.negate()));
        rows.add(new ExactLinearProgram.Constraint(terms, rhs));
        rows.add(new ExactLinearProgram.Constraint(opposite, rhs.negate()));
    }

    private static void cancellation() {
        var m = system(0);
        m.rows.clear();
        var terms = new LinkedHashMap<Integer, BigInteger>();
        for (int i = 0; i < N; i++) terms.put(i, BigInteger.ONE);
        equation(m.rows, terms, BigInteger.valueOf(N * 500_000L + 1));
        var budget = budget(16L << 20);
        try (var search = new CountEquationPeel(m.rows, m.low, m.high, budget)) {
            while (budget.searchWork() < 600) {
                long before = budget.searchWork();
                check(!search.step() && budget.searchWork() - before < 100, "Unbounded pair scan");
            }
            budget.cancel();
            try {
                search.step();
                throw new AssertionError("Ignored cancellation during repair");
            } catch (CancellationException expected) {
                check(search.counts() == null, "Published an unchecked candidate");
            }
        }
        check(budget.reservedBytes() == 0, "Cancelled repair retained memory");
    }

    private static BigInteger[] attempt(Model m, long bytes) {
        var budget = budget(bytes);
        try (var search = new CountEquationPeel(m.rows, m.low, m.high, budget)) {
            while (!search.step()) check(search.counts() == null, "Published a partial candidate");
            return search.counts();
        } finally {
            check(budget.reservedBytes() == 0, "Repair retained memory");
        }
    }

    // Most dimensions are fixed. Raw matrix width and repeated bounds
    // cannot invalidate a finite two-column equation in the original box.
    private static void embedded() {
        int dimension = 307;
        var low = new BigInteger[dimension];
        var high = new BigInteger[dimension];
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        for (int i = 0; i < dimension; i++) {
            low[i] = BigInteger.valueOf(i);
            high[i] = i < 2 ? BigInteger.TEN : low[i];
            rows.add(new ExactLinearProgram.Constraint(Map.of(i, BigInteger.ONE), high[i]));
            rows.add(new ExactLinearProgram.Constraint(Map.of(i, BigInteger.ONE.negate()), low[i].negate()));
        }
        rows.add(new ExactLinearProgram.Constraint(Map.of(0, BigInteger.TWO, 1, BigInteger.ONE), BigInteger.valueOf(19)));
        rows.add(new ExactLinearProgram.Constraint(Map.of(0, BigInteger.TWO.negate(), 1, BigInteger.ONE.negate()),
                BigInteger.valueOf(-19)));
        var budget = budget(1L << 20);
        try (var search = new CountDiophantine(rows, low, high, budget)) {
            CountFrontierChecks.finish(budget, 17, search::step);
            verify(new Model(rows, low, high), search.counts());
        }
        check(budget.reservedBytes() == 0, "Embedded equation leaked");
    }

    private static void verify(Model m, BigInteger[] point) {
        check(point != null && point.length == m.low.length, "Missing witness");
        for (int i = 0; i < point.length; i++)
            check(point[i].compareTo(m.low[i]) >= 0 && point[i].compareTo(m.high[i]) <= 0, "Out of bounds");
        for (var row : m.rows) check(sum(row.terms(), point).compareTo(row.upper()) <= 0, "Invalid original row");
    }

    private static BigInteger sum(Map<Integer, BigInteger> terms, BigInteger[] point) {
        BigInteger total = BigInteger.ZERO;
        for (var t : terms.entrySet()) total = total.add(t.getValue().multiply(point[t.getKey()]));
        return total;
    }

    private static PlanningBudget budget(long bytes) {
        return new PlanningBudget(0, WORK, WORK, PlanningBudget.CACHE_PREPARATION_WORK, bytes,
                () -> false, System::nanoTime, true);
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
