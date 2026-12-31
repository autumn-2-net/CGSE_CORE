// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicInteger;

/** Insert interleaved columns without losing scale, availability, or the old request boundary. */
public final class CountGrowingLpTest {

    private record Projection(List<ExactLinearProgram.Constraint> rows, BigInteger[] costs, int[] map,
                              double[] optimum) {}

    public static void main(String[] args) {
        for (int k : new int[]{3, 8, 20}) for (int seed = 0; seed < 4; seed++) paired(k, seed);
        staleScope();
        lifetime();
        denseAdmission();
        phaseOne();
        System.out.println("Column lift: exact separated optima, interleaving, pauses, stale RHS, missing term, changed costs and lifetime passed");
    }

    private static Projection projection(int k, int seed, boolean grow, int mutation) {
        // Each pair maximizes x + p*y subject to x >= 1, 2*x + a*y <= 16, x <= 9.
        // Before expansion x=8. For p>a/2 the unique optimum is x=1, y=14/a.
        var random = new Random(seed);
        int n = grow ? 2 * k : k;
        var costs = new BigInteger[n];
        var map = new int[k];
        var optimum = new double[n];
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        for (int i = 0; i < k; i++) {
            int a = 1 + random.nextInt(7), p = 8 + random.nextInt(100);
            int x = grow ? 2 * i + random.nextInt(2) : i, y = x ^ 1;
            map[i] = x;
            costs[x] = BigInteger.valueOf(i == 0 && mutation == 3 ? 2 : 1);
            optimum[x] = grow ? 1 : 8;
            var use = new LinkedHashMap<Integer, BigInteger>();
            if (i != 0 || mutation != 2) use.put(x, i == 0 && mutation == 6 ? BigInteger.valueOf(3) : BigInteger.TWO);
            if (grow) {
                use.put(y, BigInteger.valueOf(a));
                costs[y] = BigInteger.valueOf(p);
                optimum[y] = 14.0 / a;
            }
            rows.add(new ExactLinearProgram.Constraint(use, BigInteger.valueOf(i == 0 && mutation == 1 ? 15 : 16)));
            rows.add(new ExactLinearProgram.Constraint(Map.of(x, BigInteger.ONE.negate()), BigInteger.ONE.negate()));
            rows.add(new ExactLinearProgram.Constraint(Map.of(x, BigInteger.ONE), BigInteger.valueOf(9)));
        }
        if (mutation == 4) map[1] = map[0];
        if (mutation == 5) rows.add(rows.get(0));
        if (mutation == 7) {
            var terms = new LinkedHashMap<>(rows.get(0).terms());
            terms.put(map[1], BigInteger.ONE);
            rows.set(0, new ExactLinearProgram.Constraint(terms, rows.get(0).upper()));
        }
        return new Projection(List.copyOf(rows), costs, map, optimum);
    }

    private static CountNumericRelaxation.Result complete(CountNumericRelaxation.Session session, Projection p,
                                                         PlanningBudget budget, boolean lift) {
        for (int attempts = 0; attempts < 256; attempts++) {
            var mapping = lift && attempts == 0 ? p.map : null;
            var answer = LpTurns.visit(budget, () -> session.solve(p.costs.length, p.rows, p.costs, budget, mapping));
            if (answer != null || !session.pending()) return answer;
        }
        throw new AssertionError("No progress");
    }

    private static void check(CountNumericRelaxation.Result answer, Projection p) {
        if (answer == null || answer.phaseOneInfeasible()) throw new AssertionError("Lost feasible relaxation");
        for (int j = 0; j < p.costs.length; j++) {
            if (!(Math.abs(answer.point()[j] - p.optimum[j]) < 1e-7)) throw new AssertionError("Bad column " + j);
        }
    }

    private static void paired(int k, int seed) {
        var b = new PlanningBudget(0, 100_000, () -> false);
        try (var session = new CountNumericRelaxation.Session()) {
            var old = projection(k, seed, false, 0);
            var now = projection(k, seed, true, 0);
            check(complete(session, old, b, false), old);
            check(complete(session, now, b, true), now);
            if (session.reused() != 1 || k == 20 && session.resumed() == 0) throw new AssertionError("Lost basis");
        }
        if (b.reservedBytes() != 0) throw new AssertionError("Projection leaked");
    }

    private static void staleScope() {
        for (int changed = 1; changed <= 7; changed++) {
            var b = new PlanningBudget(0, 100_000, () -> false);
            try (var session = new CountNumericRelaxation.Session()) {
                var old = projection(8, 5, false, 0);
                var now = projection(8, 5, true, changed);
                check(complete(session, old, b, false), old);
                long before = b.threadTicks(), service = b.serviceTicks();
                var got = complete(session, now, b, true);
                long paid = b.threadTicks() - before;
                long lookup = b.serviceTicks() - service - paid;
                before = b.threadTicks();
                var cold = CountNumericRelaxation.solve(now.costs.length, now.rows, now.costs, b);
                if (paid != b.threadTicks() - before || lookup <= 0)
                    throw new AssertionError("Mismatch " + changed + " consumed " + paid + " vs cold " +
                            (b.threadTicks() - before) + " ticks, access " + lookup);
                if (session.reused() != 0 || got == null || cold == null ||
                        !Arrays.equals(got.point(), cold.point()) || !Arrays.equals(got.dual(), cold.dual()))
                    throw new AssertionError("Stale basis " + changed);
            }
            if (b.reservedBytes() != 0) throw new AssertionError("Invalidation leaked");
        }
    }

    private static void denseAdmission() {
        // Nearly every old slack is nonbasic. The lifted basis spans many
        // scheduler turns and must preserve every original coefficient.
        int width = 40;
        List<ExactLinearProgram.Constraint> a = new ArrayList<>(), c = new ArrayList<>();
        var costs = new BigInteger[width];
        var extended = new BigInteger[2 * width];
        var map = new int[width];
        var optimum = new double[2 * width];
        for (int i = 0; i < width; i++) {
            costs[i] = extended[i] = BigInteger.ONE;
            extended[i + width] = BigInteger.ONE.negate();
            map[i] = i;
            optimum[i] = 8;
        }
        for (int i = 0; i < 4 * width; i++) {
            var terms = new LinkedHashMap<Integer, BigInteger>();
            terms.put(i % width, BigInteger.ONE);
            a.add(new ExactLinearProgram.Constraint(terms, BigInteger.valueOf(8)));
            for (int j = width; j < 2 * width; j++) terms.put(j, BigInteger.ONE);
            c.add(new ExactLinearProgram.Constraint(terms, BigInteger.valueOf(8)));
        }
        var b = new PlanningBudget(0, 100_000, () -> false);
        try (var session = new CountNumericRelaxation.Session()) {
            var old = new Projection(List.copyOf(a), costs, null, Arrays.copyOf(optimum, width));
            var now = new Projection(List.copyOf(c), extended, map, optimum);
            check(complete(session, old, b, false), old);
            check(complete(session, now, b, true), now);
            if (session.reused() != 1 || session.rebuilt() != 1) throw new AssertionError("Paid lift discarded");
        }
        if (b.reservedBytes() != 0) throw new AssertionError("Dense rejection leaked");
    }

    private static void phaseOne() {
        var b = new PlanningBudget(0, 100_000, () -> false);
        try (var session = new CountNumericRelaxation.Session()) {
            var constraint = new ExactLinearProgram.Constraint(Map.of(0, BigInteger.ONE.negate()), BigInteger.ONE.negate());
            var limit = new ExactLinearProgram.Constraint(Map.of(0, BigInteger.ONE), BigInteger.ZERO);
            var impossible = new Projection(List.of(constraint, limit), new BigInteger[]{BigInteger.ONE.negate()}, null, null);
            var both = new ExactLinearProgram.Constraint(Map.of(0, BigInteger.ONE.negate(), 1, BigInteger.ONE.negate()), BigInteger.ONE.negate());
            var now = new Projection(List.of(both, limit), new BigInteger[]{BigInteger.ONE.negate(), BigInteger.ONE.negate()},
                    new int[]{0}, new double[]{0, 1});
            var answer = complete(session, impossible, b, false);
            if (answer == null || !answer.phaseOneInfeasible()) throw new AssertionError("Expected infeasible restriction");
            check(complete(session, now, b, true), now);
            if (session.reused() != 0) throw new AssertionError("Phase one became a feasible basis");
        }
        if (b.reservedBytes() != 0) throw new AssertionError("Phase one leaked");
    }

    private static void lifetime() {
        var old = projection(20, 0, false, 0);
        var now = projection(20, 0, true, 0);
        for (int after = -1; after <= 32; after++) {
            var countdown = new AtomicInteger(Integer.MAX_VALUE);
            var b = new PlanningBudget(0, 100_000, () -> countdown.getAndDecrement() == 0);
            try (var session = new CountNumericRelaxation.Session()) {
                check(complete(session, old, b, false), old);
                if (after < 0) {
                    long held = b.availableBytes() - 128;
                    b.reserve(held);
                    try {
                        var answer = complete(session, now, b, true);
                        if (answer != null) check(answer, now);
                    } finally { b.release(held); }
                    session.close();
                    if (b.reservedBytes() != 0) throw new AssertionError("Memory rejection leaked");
                    continue;
                }
                countdown.set(after);
                try {
                    check(complete(session, now, b, true), now);
                    if (countdown.get() < 0) throw new AssertionError("Ignored cancellation");
                } catch (CancellationException expected) {
                    if (b.reservedBytes() != 0) throw new AssertionError("Counter leaked on interruption");
                }
            }
            if (b.reservedBytes() != 0) throw new AssertionError("Outstanding memory");
        }
    }
}
