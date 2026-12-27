// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** Exhaustively compare each accepted pair against the original signed equality. */
public final class CountMessageSplitTest {
    private static int accepted, tuples;

    private static BigInteger sum(Map<Integer, BigInteger> terms, BigInteger[] x) {
        var value = BigInteger.ZERO;
        for (var e : terms.entrySet()) value = value.add(e.getValue().multiply(x[e.getKey()]));
        return value;
    }

    private static boolean holds(ExactLinearProgram.Constraint row, BigInteger[] x) {
        return sum(row.terms(), x).equals(row.upper());
    }

    private static void compare(Map<Integer, BigInteger> terms, BigInteger rhs, BigInteger[] low, BigInteger[] high,
                                PlanningBudget budget, boolean required) {
        var split = CountMessageSplit.find(terms, rhs, low, high, 2048, budget);
        if (split == null) {
            if (required) throw new AssertionError("Expected unique residual for " + terms);
            return;
        }
        accepted++;
        var x = low.clone();
        while (true) {
            tuples++;
            boolean both = holds(split.quotient(), x) && holds(split.remainder(), x);
            if (both != sum(terms, x).equals(rhs)) throw new AssertionError("Unequal solution sets for " + terms);
            int k = 0;
            while (k < x.length && x[k].equals(high[k])) { x[k] = low[k]; k++; }
            if (k == x.length) break;
            x[k] = x[k].add(BigInteger.ONE);
        }
    }

    public static void main(String[] args) {
        var budget = new PlanningBudget(0, 60_000_000, () -> false);
        var random = new Random(221398);
        var ambiguous = Map.of(0, BigInteger.valueOf(4099), 1, BigInteger.valueOf(3011));
        var box = new BigInteger[]{BigInteger.valueOf(7), BigInteger.valueOf(7)};
        if (CountMessageSplit.find(ambiguous, BigInteger.valueOf(21330),
                new BigInteger[]{BigInteger.ZERO, BigInteger.ZERO}, box, 2048, budget) != null)
            throw new AssertionError("Ambiguous carry used as a unique residual");
        for (int n = 0; n < 512; n++) {
            // Include a fixed coordinate, a column shared by both balances
            // and large translated bounds in both directions.
            var unit = n % 2 == 0 ? BigInteger.ONE.shiftLeft(160).add(BigInteger.valueOf(9)) :
                    BigInteger.valueOf(1000 + random.nextInt(9000));
            var low = new BigInteger[5];
            var high = new BigInteger[5];
            var x = new BigInteger[5];
            var row = new LinkedHashMap<Integer, BigInteger>();
            for (int i = 0; i < 5; i++) {
                long sign = random.nextBoolean() ? 1 : -1;
                low[i] = BigInteger.valueOf(random.nextInt(9) - 4);
                if (n % 3 == 0) low[i] = low[i].add(BigInteger.valueOf(sign).shiftLeft(140));
                int width = i == 4 ? 0 : random.nextInt(3) + 1;
                high[i] = low[i].add(BigInteger.valueOf(width));
                x[i] = low[i].add(BigInteger.valueOf(random.nextInt(width + 1)));
                long a = switch (i) { case 0 -> 2; case 1 -> 3; case 2 -> 5; default -> 0; };
                long b = i < 2 ? 0 : random.nextInt(11) + 1;
                row.put(i, unit.multiply(BigInteger.valueOf(sign * a)).subtract(BigInteger.valueOf(b)));
            }
            var target = sum(row, x);
            compare(row, target, low, high, budget, true);
            compare(row, target.subtract(BigInteger.ONE), low, high, budget, false);
            row.replaceAll((i, a) -> BigInteger.valueOf(random.nextInt(10000) + 1).multiply(BigInteger.valueOf(i % 2 == 0 ? 1 : -1)));
            compare(row, sum(row, x), low, high, budget, false);
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("Split work leaked");
        System.out.println("Integer sum splits checked " + accepted + " accepted pairs and " + tuples + " tuples");
    }
}
