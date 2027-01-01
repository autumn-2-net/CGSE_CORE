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
            try (var elimination = solve(new BigInteger[][]{pivot, row}, n, budget)) {
                while (!elimination.step()) {}
                check(elimination.basis() != null, "Precision truncated the row at " + sample);
                // Pivot order can change. Compare the full primitive basis
                // against the independently reduced, exact second row.
                checkBasis(new BigInteger[][]{pivot, expected}, n, elimination.basis());
                for (var v : elimination.basis()) check(dot(row, v).signum() == 0, "Original row violated");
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
            try (var elimination = solve(matrix, n, budget)) {
                while (!elimination.step()) {}
                var basis = elimination.basis();
                check(basis != null && basis.size() == n - rank, "Partial vector escaped");
                check(Arrays.equals(dense(basis.get(0)), expectedVector), "Nullspace scaling changed at " + sample);
                for (int i = 0; i < basis.size(); i++) {
                    var actual = dense(basis.get(i));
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
        scaledTails();
        wideReserve();
        supplyChanges();
        implicitZeros();
        sparseRing();
        sparsePairs();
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

    private static ConservationElimination solve(BigInteger[][] rows, int width, PlanningBudget budget) {
        var pass = new ConservationElimination(width, budget);
        for (var row : rows) {
            for (int i = 0; i < width; i++) if (row[i] != null && !pass.add(i, row[i])) return pass;
            pass.endRow();
        }
        return pass;
    }

    private static BigInteger[] dense(ConservationRay v) {
        var result = new BigInteger[v.width()];
        Arrays.fill(result, BigInteger.ZERO);
        for (int i = 0; i < v.size(); i++) result[v.column(i)] = v.weight(i);
        return result;
    }

    private static BigInteger dot(BigInteger[] row, ConservationRay v) {
        BigInteger sum = BigInteger.ZERO;
        for (int i = 0; i < v.size(); i++) sum = sum.add(row[v.column(i)].multiply(v.weight(i)));
        return sum;
    }

    // Independent dense elimination in original row order, with no
    // degree pivoting, support index or deferred rescaling.
    private static void checkBasis(BigInteger[][] rows, int width, List<ConservationRay> actual) {
        var matrix = Arrays.stream(rows).map(BigInteger[]::clone).toArray(BigInteger[][]::new);
        var pivots = new int[width];
        int rank = 0, index = 0;
        for (int c = 0; c < width; c++) {
            int i = rank;
            while (i < matrix.length && matrix[i][c].signum() == 0) i++;
            if (i == matrix.length) {
                var expected = new BigInteger[width];
                Arrays.fill(expected, BigInteger.ZERO);
                expected[c] = BigInteger.ONE;
                for (int k = rank - 1; k >= 0; k--) {
                    BigInteger sum = BigInteger.ZERO;
                    for (int j = pivots[k] + 1; j <= c; j++)
                        sum = sum.add(matrix[k][j].multiply(expected[j]));
                    var divisor = matrix[k][pivots[k]];
                    var scale = divisor.abs().divide(divisor.gcd(sum));
                    for (int j = 0; j <= c; j++) expected[j] = expected[j].multiply(scale);
                    expected[pivots[k]] = sum.multiply(scale).negate().divide(divisor);
                }
                var vector = actual.get(index++);
                check(Arrays.equals(expected, dense(vector)), "Sparse basis differs from dense oracle");
                for (var eq : rows) check(dot(eq, vector).signum() == 0, "Nonzero residual");
                continue;
            }
            var pivot = matrix[i];
            matrix[i] = matrix[rank];
            matrix[rank] = pivot;
            for (i = rank + 1; i < matrix.length; i++) {
                var row = matrix[i];
                var factor = row[c];
                if (factor.signum() == 0) continue;
                for (int j = c; j < width; j++)
                    row[j] = row[j].multiply(pivot[c]).subtract(factor.multiply(pivot[j]));
                var gcd = BigInteger.ZERO;
                for (var v : row) gcd = gcd.gcd(v);
                if (gcd.signum() > 0) for (int j = c; j < width; j++) row[j] = row[j].divide(gcd);
            }
            pivots[rank++] = c;
        }
        check(index == actual.size(), "Wrong nullity");
    }

    private static void implicitZeros() {
        var random = new Random(839467);
        for (int sample = 0; sample < 512; sample++) {
            int width = 1 + random.nextInt(23), height = random.nextInt(2 * width + 1);
            var rows = new BigInteger[height][width];
            for (var row : rows) for (int j = 0; j < width; j++)
                row[j] = random.nextBoolean() ? BigInteger.valueOf(random.nextInt(9) - 4) : BigInteger.ZERO;
            var b = budget();
            try (var pass = solve(rows, width, b)) {
                while (!pass.step()) {}
                checkBasis(rows, width, pass.basis());
            }
            check(b.reservedBytes() == 0, "Implicit workspace leaked");
        }
    }

    private static void sparsePairs() {
        int n = 4096;
        var budget = new PlanningBudget(0, 1_000_000, 2L << 20, () -> false, System::nanoTime);
        try (var pass = new ConservationElimination(n, budget)) {
            for (int i = 0; i < n; i += 2) {
                check(pass.add(i, BigInteger.ONE.negate()) && pass.add(i + 1, BigInteger.ONE), "Pair rejected");
                pass.endRow();
            }
            int visits = 0;
            while (!CountFrontierChecks.visit(budget, 1, pass::step))
                check(++visits < 1_000_000, "No progress in sparse substitution");
            var basis = pass.basis();
            check(basis != null && basis.size() == n / 2, "Lost a free coordinate");
            for (int i = 0; i < basis.size(); i++) {
                var ray = basis.get(i);
                check(ray.size() == 2 && ray.get(2 * i).equals(BigInteger.ONE) &&
                        ray.get(2 * i + 1).equals(BigInteger.ONE), "Incorrect sparse pair");
            }
            check(budget.reservedBytes() < budget.peakBytes(), "Held matrix throughout validation");
        }
        check(budget.reservedBytes() == 0, "Pair workspace leaked");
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
        // Equal-size supports with only their leading entry in common:
        // either pivot introduces 31 new columns into the other row.
        var matrix = new BigInteger[2][64];
        Arrays.fill(matrix[0], 0, 32, BigInteger.ONE);
        Arrays.fill(matrix[1], 32, 63, BigInteger.ONE);
        matrix[1][0] = BigInteger.ONE;
        for (long limit : new long[]{1024, ConservationElimination.estimate(64, 2, 64)}) {
            var b = new PlanningBudget(0, 1_000_000, limit, () -> false, System::nanoTime);
            try (var pass = solve(matrix, 64, b)) {
                long input = b.reservedBytes();
                if (limit > 1024) check(input > 0 && input == limit, "Did not reach fill-in");
                while (!pass.step()) {}
                check(pass.basis() == null && b.peakBytes() <= limit, "Uncharged fill-in or partial basis");
            }
            check(b.reservedBytes() == 0, "Declined elimination leaked");
        }
    }

    /** Pivot-only cancellation, a unit in the untouched tail, a shared
     * non-unit divisor, a wide coefficient and a negative word boundary. */
    private static void scaledTails() {
        var random = new Random(9201);
        for (int i = 0; i < 96; i++) {
            BigInteger d = BigInteger.valueOf(6L * (1 + i));
            if (i % 5 == 0) d = d.shiftLeft(130);
            if (i == 1) d = BigInteger.valueOf(Long.MIN_VALUE);
            BigInteger a = BigInteger.valueOf(2L * (i + 1));
            var row = vector(random, 9, i);
            row[0] = a;
            row[1] = a.add(BigInteger.valueOf(i % 3));
            row[2] = switch (i % 3) {
                case 0 -> BigInteger.ONE;
                case 1 -> BigInteger.valueOf(Long.MIN_VALUE);
                default -> d;
            };
            var pivot = new BigInteger[9];
            Arrays.fill(pivot, BigInteger.ZERO);
            pivot[0] = pivot[1] = d;
            var rows = new BigInteger[][]{pivot, row, vector(random, 9, i + 1)};
            var budget = budget();
            try (var pass = solve(rows, 9, budget)) {
                CountFrontierChecks.finish(budget, 17, pass::step);
                checkBasis(rows, 9, pass.basis());
            }
            check(budget.reservedBytes() == 0, "Tail normalization workspace leaked");
        }
    }

    private static void wideReserve() {
        var recipes = List.of(
                new GraphRecipe<>("ab", "ab", List.of(new GraphRecipe.Slot<>("A", 1)), Map.of("B", 1L)),
                new GraphRecipe<>("ba", "ba", List.of(new GraphRecipe.Slot<>("B", 1)), Map.of("A", 1L)));
        var compiler = new GraphCompiler<>(recipes);
        var reserve = BigInteger.ONE.shiftLeft(90);
        var goals = PlanningInventory.exactSnapshot(Map.of("A", reserve));
        // The long views are identical. The exact surplus alone determines
        // whether one B can be delivered while retaining the A reserve.
        for (int surplus : new int[]{0, 1, 0}) {
            var stock = PlanningInventory.exactSnapshot(Map.of("A", reserve.add(BigInteger.valueOf(surplus))));
            var budget = budget();
            try (var pass = new ConservationAnalysis<>(compiler, "B", 1, stock, Set.of(), goals, Set.of(), budget)) {
                while (!pass.step()) {}
                check(pass.blocked() == (surplus == 0), "Wide reserve lost in conservation");
            }
            check(budget.reservedBytes() == 0, "Wide reserve workspace leaked");
            var order = new CapturedBounds.Order<>("B", 1, stock, Set.of(), goals, false);
            check(order.demand("A").equals(BigInteger.valueOf(-surplus)), "Wide reserve lost in price bound");
        }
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
