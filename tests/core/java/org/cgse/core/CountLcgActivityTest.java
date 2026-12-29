// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** Sequential bound changes must preserve exact row sums even when a long sum overflows or cancels. */
public final class CountLcgActivityTest {
    private static final BigInteger MIN = BigInteger.valueOf(Long.MIN_VALUE), MAX = BigInteger.valueOf(Long.MAX_VALUE);
    public static void main(String[] args) {
        // A sum crossing MAX, a single overflowing product, and a sum
        // cancelling two individually overflowing intermediate products.
        checkPair(BigInteger.ONE, BigInteger.ONE, MAX.subtract(BigInteger.ONE), BigInteger.valueOf(3));
        checkPair(MAX, BigInteger.ONE, BigInteger.TWO, BigInteger.ZERO);
        checkPair(MAX, MAX.negate(), BigInteger.TWO, BigInteger.TWO);
        randomTransitions();
    }

    private static void checkPair(BigInteger a, BigInteger b, BigInteger x, BigInteger y) {
        var terms = Map.of(0, a, 1, b);
        var point = new BigInteger[]{x, y};
        var low = new BigInteger[]{BigInteger.ZERO, BigInteger.ZERO};
        var high = new BigInteger[]{x.add(BigInteger.ONE), y.add(BigInteger.ONE)};
        checkRows(List.of(terms), low, high, point);
    }

    private static void randomTransitions() {
        var random = new Random(20261011);
        BigInteger[] coefficients = {BigInteger.ZERO, BigInteger.ONE, BigInteger.ONE.negate(), BigInteger.TWO,
                BigInteger.valueOf(-7), MAX, MAX.negate(), MIN, BigInteger.ONE.shiftLeft(129)};
        for (int test = 0; test < 180; test++) {
            int n = 9;
            BigInteger origin = switch (test % 6) {
                case 1 -> MIN;
                case 2 -> MAX.subtract(BigInteger.valueOf(7));
                case 3 -> BigInteger.valueOf(-3);
                case 4 -> BigInteger.ONE.shiftLeft(130);
                default -> BigInteger.ZERO;
            };
            BigInteger[] low = new BigInteger[n], high = new BigInteger[n];
            Arrays.fill(low, origin);
            Arrays.fill(high, origin.add(BigInteger.valueOf(7)));
            if (test % 6 == 5) high[n - 1] = null;
            var rows = new ArrayList<Map<Integer, BigInteger>>();
            for (int r = 0; r < 5; r++) {
                var terms = new LinkedHashMap<Integer, BigInteger>();
                for (int i = 0; i < n; i++) {
                    BigInteger a = test % 3 == 0 ? BigInteger.valueOf(random.nextInt(15) - 7) :
                            coefficients[random.nextInt(coefficients.length)];
                    terms.put(i, a);
                }
                rows.add(terms);
            }
            var point = new BigInteger[n];
            for (int i = 0; i < n; i++) point[i] = origin.add(BigInteger.valueOf(random.nextInt(8)));
            checkRows(rows, low, high, point);
        }
    }

    private static void checkRows(List<Map<Integer, BigInteger>> terms, BigInteger[] low, BigInteger[] high,
                                  BigInteger[] point) {
        var fixing = new ArrayList<ExactLinearProgram.Constraint>();
        for (int i = 0; i < low.length; i++) {
            fixing.add(new ExactLinearProgram.Constraint(Map.of(i, BigInteger.ONE.negate()), point[i].negate()));
            fixing.add(new ExactLinearProgram.Constraint(Map.of(i, BigInteger.ONE), point[i]));
        }
        for (boolean impossible : new boolean[]{false, true}) {
            var weighted = new ArrayList<ExactLinearProgram.Constraint>();
            for (var row : terms) {
                BigInteger exact = BigInteger.ZERO;
                for (var entry : row.entrySet()) exact = exact.add(entry.getValue().multiply(point[entry.getKey()]));
                if (impossible && weighted.isEmpty()) exact = exact.subtract(BigInteger.ONE);
                weighted.add(new ExactLinearProgram.Constraint(row, exact));
            }
            for (boolean delayed : new boolean[]{false, true}) {
                // Delayed fixing lets existing rows react to both endpoint
                // directions. Reversed order checks freshly computed minima.
                var rows = new ArrayList<>(delayed ? weighted : fixing);
                rows.addAll(delayed ? fixing : weighted);
                var budget = new PlanningBudget(0, 4_000_000, 64L << 20, () -> false, System::nanoTime);
                try (var search = new CountLcg(rows, low, high, budget, true)) {
                    CountFrontierChecks.finish(budget, 23, search::step);
                    var answer = HistoricalCountAssertions.retained(rows, low, high, search);
                    if (impossible) {
                        if (!search.infeasible() || HistoricalCountAssertions.replay(rows, low, high,
                                search.certificate(), 2_000_000) != CountProof.Verdict.VERIFIED)
                            throw new AssertionError("Missed contradiction one below exact sum");
                    } else if (!Arrays.equals(answer, point)) throw new AssertionError("Changed fixed row sum");
                }
                if (budget.reservedBytes() != 0) throw new AssertionError("Activity reservation");
            }
        }
    }
}
