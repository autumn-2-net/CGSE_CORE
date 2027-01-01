// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** Elimination and nullspace vectors checked against unreduced exact arithmetic. */
public final class ConservationArithmeticTest {
    public static void main(String[] args) {
        var random = new Random(2026101408L);
        int wide = 0, nonzero = 0;
        for (int sample = 0; sample < 4096; sample++) {
            int n = 2 + random.nextInt(12);
            var pivot = vector(random, n, sample);
            var row = vector(random, n, sample + 1);
            if (pivot[0].signum() == 0) pivot[0] = BigInteger.ONE;
            if (sample % 9 == 0) row = pivot.clone();
            var expected = row.clone();
            var gcd = BigInteger.ZERO;
            if (row[0].signum() != 0) {
                for (int j = 0; j < n; j++) {
                    expected[j] = row[j].multiply(pivot[0]).subtract(pivot[j].multiply(row[0]));
                    if (expected[j].bitLength() > 4096) wide++;
                    gcd = gcd.gcd(expected[j]);
                }
                if (gcd.signum() > 0) for (int j = 0; j < n; j++) expected[j] = expected[j].divide(gcd);
            }
            var budget = budget();
            try (var elimination = new ConservationElimination(new BigInteger[][]{pivot, row}, n, budget)) {
                while (!elimination.step()) {}
                check(elimination.basis() != null, "Precision truncated the row at " + sample);
                check(Arrays.equals(row, expected), "Eliminated row changed at " + sample);
            }
            check(budget.reservedBytes() == 0, "Elimination workspace leaked");
            int rank = random.nextInt(n);
            var matrix = new BigInteger[rank][n];
            for (int i = 0; i < rank; i++) {
                matrix[i] = vector(random, n, sample + i);
                Arrays.fill(matrix[i], 0, i, BigInteger.ZERO);
                if (matrix[i][i].signum() == 0) matrix[i][i] = BigInteger.ONE;
            }
            var expectedVector = new BigInteger[n]; Arrays.fill(expectedVector, BigInteger.ZERO);
            expectedVector[rank] = BigInteger.ONE;
            for (int i = rank - 1; i >= 0; i--) {
                var sum = BigInteger.ZERO;
                for (int j = i + 1; j < n; j++) { sum = sum.add(matrix[i][j].multiply(expectedVector[j])); }
                var scale = matrix[i][i].abs().divide(matrix[i][i].gcd(sum));
                for (int j = 0; j < n; j++) {
                    expectedVector[j] = expectedVector[j].multiply(scale);
                }
                expectedVector[i] = sum.multiply(scale).negate().divide(matrix[i][i]);
            }
            budget = budget();
            try (var elimination = new ConservationElimination(matrix, n, budget)) {
                while (!elimination.step()) {}
                var basis = elimination.basis();
                check(basis != null && basis.size() == n - rank, "Partial vector escaped");
                check(Arrays.equals(basis.get(0), expectedVector), "Nullspace scaling changed at " + sample);
                for (int i = 0; i < basis.size(); i++) {
                    var actual = basis.get(i);
                    check(actual[rank + i].signum() != 0, "Zero vector");
                    for (var equation : matrix) {
                        var sum = BigInteger.ZERO;
                        for (int j = 0; j < n; j++) sum = sum.add(equation[j].multiply(actual[j]));
                        check(sum.signum() == 0, "Vector fails original equation");
                    }
                    nonzero++;
                }
            }
            check(budget.reservedBytes() == 0, "Nullspace workspace leaked");
        }
        check(wide > 20 && nonzero > 2000, "Insufficient exact/precision coverage");
        supplyChanges();
        implicitZeros();
        sparseRing();
        fillIn();
        System.out.println("Conservation arithmetic: 8192 exact row/vector comparisons, original nullspace equations, wide coefficients and changed supply passed");
    }

    private static BigInteger[] vector(Random random, int n, int sample) {
        var values = new BigInteger[n];
        for (int j = 0; j < n; j++) {
            int bits = sample % 17 == 0 ? 2048 : sample % 29 == 0 ? 4096 : sample % 5 == 0 ? 160 : 12;
            values[j] = new BigInteger(bits, random);
            if (random.nextBoolean()) values[j] = values[j].negate();
            if (sample % 7 == 0) values[j] = values[j].shiftLeft(12);
            if (random.nextInt(4) == 0) values[j] = BigInteger.ZERO;
        }
        return values;
    }

    // Same arithmetic and pivot order, including fill-in, GCD reduction
    // and row swaps. Only absent coefficients have a different encoding.
    private static void implicitZeros() {
        var random = new Random(839467);
        for (int sample = 0; sample < 512; sample++) {
            int width = 1 + random.nextInt(23), height = random.nextInt(2 * width + 1);
            var sparse = new BigInteger[height][width];
            var dense = new BigInteger[height][width];
            for (int i = 0; i < height; i++) for (int j = 0; j < width; j++) {
                var value = BigInteger.valueOf(random.nextInt(9) - 4);
                if (random.nextBoolean()) sparse[i][j] = dense[i][j] = value;
                else dense[i][j] = BigInteger.ZERO;
            }
            var b = budget();
            try (var pass = new ConservationElimination(sparse, width, b);
                 var reference = new ConservationElimination(dense, width, b)) {
                while (!pass.step()) {}
                while (!reference.step()) {}
                check(pass.basis() != null && reference.basis() != null &&
                        Arrays.deepEquals(pass.basis().toArray(), reference.basis().toArray()),
                        "Implicit zero mismatch " + sample);
            }
            check(b.reservedBytes() == 0, "Implicit workspace leaked");
        }
    }

    private static void sparseRing() {
        int size = 128;
        var recipes = new ArrayList<GraphRecipe<String>>();
        for (int i = 0; i < size; i++) {
            String id = "r" + i;
            recipes.add(new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>("k" + i, 1)),
                    Map.of("k" + ((i + 1) % size), 1L)));
        }
        for (int n : new int[]{1, 2}) {
            var b = new PlanningBudget(0, 1_000_000, 384L << 10, () -> false, System::nanoTime);
            try (var pass = new ConservationAnalysis<>(new GraphCompiler<>(recipes), "k1", n,
                    Map.of("k0", 1L), Set.of(), Map.of(), Set.of(), b)) {
                while (!pass.step()) {}
                check(pass.blocked() == (n > 1), "ring conserves exactly one token");
            }
            check(b.reservedBytes() == 0, "sparse matrix leaked");
        }
    }

    private static void fillIn() {
        // A dense pivot fills the previously empty tail of a singleton row.
        // The caller already owns the input. Only growth is charged here.
        var matrix = new BigInteger[2][64];
        Arrays.fill(matrix[0], BigInteger.ONE);
        Arrays.fill(matrix[1], BigInteger.ZERO);
        matrix[1][0] = BigInteger.ONE;
        var b = new PlanningBudget(0, 1_000_000, 1024, () -> false, System::nanoTime);
        try (var pass = new ConservationElimination(matrix, 64, b)) {
            while (!pass.step()) {}
            check(pass.basis() == null && b.peakBytes() > 0, "uncharged fill-in or partial basis");
        }
        check(b.reservedBytes() == 0, "declined elimination leaked");
    }

    private static void supplyChanges() {
        var recipes = new ArrayList<GraphRecipe<String>>();
        recipes.add(new GraphRecipe<>("ab", "ab", List.of(new GraphRecipe.Slot<>("A", 1)), Map.of("B", 1L)));
        recipes.add(new GraphRecipe<>("ba", "ba", List.of(new GraphRecipe.Slot<>("B", 1)), Map.of("A", 1L)));
        for (int variant = 0; variant < 5; variant++) {
            if (variant == 3) recipes.add(new GraphRecipe<>("supply", "supply", List.of(), Map.of("A", 1L)));
            var budget = budget();
            try (var analysis = new ConservationAnalysis<>(new GraphCompiler<>(recipes), "B", variant == 1 ? 4 : 6,
                    Map.of("A", 5L), variant == 2 ? Set.of("A") : Set.of(), Map.of(),
                    variant == 4 ? Set.of("supply") : Set.of(), budget)) {
                while (!analysis.step()) {}
                check(analysis.blocked() == (variant == 0 || variant == 4), "Old resource bound escaped supply scope " + variant);
            }
            check(budget.reservedBytes() == 0, "Full analysis workspace leaked");
        }
    }

    private static PlanningBudget budget() { return new PlanningBudget(0, 1_000_000, 16L << 20, () -> false, System::nanoTime); }
    private static void check(boolean condition, String message) { if (!condition) throw new AssertionError(message); }
}
