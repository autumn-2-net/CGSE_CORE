// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** Exact wide boundaries, signed cancellation and explanations survive arithmetic shortcuts. */
public final class PropagationArithmeticTest {
    private static final BigInteger[] VALUES = {BigInteger.ZERO, BigInteger.ONE, BigInteger.ONE.negate(), BigInteger.TWO,
            BigInteger.valueOf(Long.MIN_VALUE), BigInteger.valueOf(Long.MAX_VALUE),
            BigInteger.ONE.shiftLeft(63), BigInteger.ONE.shiftLeft(129).negate()};

    public static void main(String[] args) throws Exception {
        for (BigInteger a : VALUES) for (BigInteger b : VALUES)
            check(a.multiply(b).equals(CheckedAmounts.product(a, b)), "signed product");
        for (int i = 0; i <= 64; i++) for (int j = 0; j <= 64; j++) {
            var a = BigInteger.ONE.shiftLeft(i).negate();
            var b = BigInteger.ONE.shiftLeft(j).negate();
            check(a.multiply(b).equals(CheckedAmounts.product(a, b)), "negative powers of two");
            check(a.multiply(b.negate()).equals(CheckedAmounts.product(a, b.negate())), "mixed signs");
        }
        var addProduct = CountBounds.class.getDeclaredMethod("addProduct", BigInteger.class, BigInteger.class, BigInteger.class);
        addProduct.setAccessible(true);
        for (BigInteger sum : VALUES) for (BigInteger a : VALUES) for (BigInteger b : VALUES)
            check(sum.add(a.multiply(b)).equals(addProduct.invoke(null, sum, a, b)), "multiply-add overflow");
        var residual = CountBounds.class.getDeclaredMethod("residual", BigInteger.class, BigInteger.class, BigInteger.class, BigInteger.class);
        residual.setAccessible(true);
        for (BigInteger limit : VALUES) for (BigInteger finite : VALUES) for (BigInteger coefficient : VALUES) for (BigInteger bound : VALUES)
            check(limit.subtract(finite.subtract(coefficient.multiply(bound))).equals(residual.invoke(null, limit, finite, coefficient, bound)),
                    "residual overflow or cancellation");
        for (BigInteger limit : VALUES) for (BigInteger coefficient : VALUES) if (coefficient.signum() < 0) {
            // The kernel may propagate in translated, signed coordinates.
            // Its answer is the first integer x satisfying coefficient * x <= limit.
            BigInteger lower = CountBounds.lowerQuotient(limit, coefficient);
            check(coefficient.multiply(lower).compareTo(limit) <= 0 &&
                    coefficient.multiply(lower.subtract(BigInteger.ONE)).compareTo(limit) > 0,
                    "not the tight lower bound for " + coefficient + " * x <= " + limit);
            // Only physical firing counts intersect this interval with x >= 0.
            check(CheckedAmounts.ceilDiv(limit.negate(), coefficient.negate()).equals(lower.max(BigInteger.ZERO)),
                    "nonnegative firing count changed");
        }
        for (BigInteger a : VALUES) for (BigInteger b : VALUES) if (b.signum() > 0) {
            BigInteger expected = a.signum() <= 0 ? BigInteger.ZERO : a.subtract(BigInteger.ONE).divide(b).add(BigInteger.ONE);
            check(CheckedAmounts.ceilDiv(a, b).equals(expected), "ceil division changed");
        }
        Random random = new Random(20261011);
        for (int trial = 0; trial < 600; trial++) {
            int n = 2 + random.nextInt(7);
            BigInteger[] witness = new BigInteger[n];
            for (int i = 0; i < n; i++) witness[i] = VALUES[random.nextInt(VALUES.length)].abs();
            List<ExactLinearProgram.Constraint> rows = new ArrayList<>();
            for (int r = 0; r < 12; r++) {
                Map<Integer, BigInteger> terms = new LinkedHashMap<>();
                BigInteger rhs = BigInteger.valueOf(random.nextInt(3));
                for (int i = 0; i < n; i++) {
                    BigInteger coefficient = VALUES[random.nextInt(VALUES.length)];
                    if (coefficient.signum() != 0) terms.put(i, coefficient);
                    rhs = rhs.add(coefficient.multiply(witness[i]));
                }
                rows.add(new ExactLinearProgram.Constraint(terms, rhs));
            }
            // Exact fixing exercises residue tightening and branch reasons,
            // including products much wider than the returned variable bound.
            for (int i = 0; i < n; i++) {
                rows.add(new ExactLinearProgram.Constraint(Map.of(i, BigInteger.ONE), witness[i]));
                rows.add(new ExactLinearProgram.Constraint(Map.of(i, BigInteger.ONE.negate()), witness[i].negate()));
            }
            var budget = new PlanningBudget(0, 4_000_000, 64L << 20, () -> false, System::nanoTime);
            try (var bounds = new CountBounds(n, rows, budget, 12)) {
                while (!bounds.step()) {}
                check(!bounds.blocked(), "valid wide witness rejected: " + trial);
                check(Arrays.equals(witness, bounds.lowerBounds()) && Arrays.equals(witness, bounds.upperBounds()),
                        "fixed witness changed: " + trial);
            }
            check(budget.reservedBytes() == 0, "propagation memory leaked");
        }
        System.out.println("Propagation arithmetic: exact products, signed ceilings and 600 wide fixed witnesses passed");
    }

    private static void check(boolean condition, String message) { if (!condition) throw new AssertionError(message); }
}
