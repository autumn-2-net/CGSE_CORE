// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import static java.math.BigInteger.*;
import static org.cgse.core.ExactLinearProgram.Constraint;

/** The caller owns an interval. With no upper bound, a negative term
 *  can impose a negative floor before another row supplies the ceiling. */
public final class CountSignedBoundsTest {
    private static void check(boolean ok, Object why) {
        if (!ok) throw new AssertionError(why);
    }

    private static void run(List<Constraint> rows, BigInteger[] low, BigInteger[] high,
                            BigInteger[] witness, long memory, int stop) {
        var budget = new PlanningBudget(0, 100_000, memory, () -> false, System::nanoTime);
        var initialLow = low.clone();
        var initialHigh = high.clone();
        try (var propagation = CountBounds.propagateInto(low, high, rows, budget)) {
            if (memory == 1) check(propagation.declined(), "memory refusal");
            for (int at = 0; at < stop && !propagation.step(); at++) {}
            check(!propagation.blocked(), rows);
            for (int i = 0; i < witness.length; i++) {
                check(initialLow[i].compareTo(low[i]) <= 0 && low[i].compareTo(witness[i]) <= 0, rows);
                check(high[i] == null || high[i].compareTo(witness[i]) >= 0, rows);
                if (initialHigh[i] != null) check(high[i] != null && initialHigh[i].compareTo(high[i]) >= 0, rows);
            }
            if (memory == 1) check(Arrays.equals(low, initialLow) && Arrays.equals(high, initialHigh), rows);
        }
        check(budget.reservedBytes() == 0, "interval workspace");
    }

    private static void endpoint(BigInteger limit, BigInteger magnitude, BigInteger expected) {
        var lower = new Constraint(Map.of(0, magnitude.negate()), limit);
        var upper = new Constraint(Map.of(0, ONE), expected);
        for (var rows : List.of(List.of(lower, upper), List.of(upper, lower))) {
            for (int stop : new int[]{1, 32}) {
                BigInteger[] lo = {expected.subtract(TWO)}, hi = {null};
                run(rows, lo, hi, new BigInteger[]{expected}, 1L << 20, stop);
                if (rows.get(0) == lower || stop > 1) check(expected.equals(lo[0]), lo[0]);
                if (stop > 1) check(expected.equals(hi[0]), hi[0]);
            }
        }
        run(List.of(lower, upper), new BigInteger[]{expected.subtract(TWO)}, new BigInteger[]{null},
                new BigInteger[]{expected}, 1, 32);
    }

    public static void main(String[] args) {
        // -x <= 1 and x <= -1. The only witness is x = -1.
        endpoint(ONE, ONE, ONE.negate());
        endpoint(valueOf(7), valueOf(3), valueOf(-2));
        endpoint(valueOf(-7), valueOf(3), valueOf(3));
        endpoint(ZERO, valueOf(17), ZERO);
        endpoint(valueOf(Long.MIN_VALUE), ONE, ONE.shiftLeft(63));
        endpoint(ONE.shiftLeft(134).add(ONE), TWO, ONE.shiftLeft(133).negate());
        var random = new Random(5980631);
        for (int id = 0; id < 192; id++) {
            BigInteger[] point = new BigInteger[4], low = new BigInteger[4], high = new BigInteger[4];
            for (int i = 0; i < point.length; i++) {
                point[i] = valueOf(random.nextInt(15) - 7);
                low[i] = point[i].subtract(valueOf(random.nextInt(6)));
                if (random.nextBoolean()) high[i] = point[i].add(valueOf(random.nextInt(6)));
            }
            var rows = new ArrayList<Constraint>();
            for (int j = 0; j < 12; j++) {
                var terms = new TreeMap<Integer, BigInteger>();
                BigInteger upper = valueOf(random.nextInt(3));
                for (int i = 0; i < point.length; i++) {
                    int a = random.nextInt(7) - 3;
                    if (a == 0 || random.nextBoolean()) continue;
                    terms.put(i, valueOf(a));
                    upper = upper.add(point[i].multiply(valueOf(a)));
                }
                if (!terms.isEmpty()) rows.add(new Constraint(terms, upper));
            }
            run(rows, low.clone(), high.clone(), point, 4L << 20, 10_000);
            Collections.reverse(rows);
            run(rows, low, high, point, 4L << 20, id % 6 + 1);
        }
    }
}
