// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import static org.cgse.core.PlanningBudget.Operation.*;

/** Fraction-free row reduction and back substitution. The caller owns the
 * original long-coefficient matrix. A partial basis is never published. */
final class ConservationElimination implements AutoCloseable {
    private final BigInteger[][] matrix;
    private final int columns;
    private final int[] pivots;
    private final PlanningBudget budget;
    private final List<BigInteger[]> basis = new ArrayList<>();
    private int rank, column, row, j, free, nextPivot, filled;
    private BigInteger factor, gcd, sum, scale;
    private BigInteger[] vector;
    private boolean reducing, dividing, solving, done, declined;
    private long memory, growth, peakGrowth;

    ConservationElimination(BigInteger[][] matrix, int columns, PlanningBudget budget) {
        this.matrix = matrix;
        this.columns = columns;
        this.budget = budget;
        pivots = new int[Math.min(matrix.length, columns)];
    }

    // Every slot needs a reference, but the zero slots share BigInteger.ZERO.
    // Nonzero coefficients include the object and two magnitude words.
    static final long COEFFICIENT_BYTES = 64L;

    static long rowBytes(int columns, long entries) {
        return 48L + 8L * columns + COEFFICIENT_BYTES * Math.min(columns, entries);
    }

    static long vectorBytes(int n) { return rowBytes(n, n); }

    /** Initialize only the part of an exact row paid for by this visit. */
    static int initialize(BigInteger[] values, int from, PlanningBudget budget) {
        do {
            int size = budget.scanBatch(values.length - from);
            budget.operations(SCAN, 0, size);
            Arrays.fill(values, from, from + size, BigInteger.ZERO);
            from += size;
        } while (from < values.length && budget.continueTurn());
        return from;
    }

    static long extra(BigInteger value) {
        return 8L * (value.bitLength() / 64);
    }

    private boolean reserve(long bytes) {
        if (!budget.tryReserveSpare(bytes)) {
            declined = true;
            return false;
        }
        memory += bytes;
        return true;
    }

    private static BigInteger coefficient(BigInteger[] row, int column) {
        var value = row[column];
        return value == null ? BigInteger.ZERO : value;
    }

    private boolean put(BigInteger[] values, int index, BigInteger value) {
        var previous = coefficient(values, index);
        growth += extra(value) - extra(previous);
        if (previous.signum() == 0) growth += COEFFICIENT_BYTES;
        if (value.signum() == 0) {
            value = BigInteger.ZERO;
            growth -= COEFFICIENT_BYTES;
        }
        if (growth > peakGrowth) {
            if (!reserve(growth - peakGrowth)) return false;
            peakGrowth = growth;
        }
        values[index] = value;
        return true;
    }

    boolean step() {
        if (done) return true;
        do {
            if (solving) solve();
            else eliminate();
        } while (!done && !declined && budget.continueTurn());
        if (declined) done = true;
        return done;
    }

    List<BigInteger[]> basis() {
        if (!done) throw new IllegalStateException("Incomplete conservation basis");
        return declined ? null : basis;
    }

    private void eliminate() {
        if (!reducing) {
            if (column == columns || rank == matrix.length) {
                solving = true;
                return;
            }
            if (row == matrix.length) {
                row = rank;
                column++;
                return;
            }
            budget.operation(SCAN, 0);
            if (coefficient(matrix[row], column).signum() == 0) { row++; return; }
            BigInteger[] swap = matrix[rank];
            matrix[rank] = matrix[row];
            matrix[row] = swap;
            reducing = true;
            row = rank + 1;
            return;
        }
        if (row == matrix.length) {
            pivots[rank++] = column++;
            reducing = false;
            row = rank;
            return;
        }
        BigInteger[] values = matrix[row], pivot = matrix[rank];
        if (factor == null) {
            budget.operation(SCAN, 0);
            if (coefficient(values, column).signum() == 0) { row++; return; }
            factor = values[column];
            gcd = BigInteger.ZERO;
            j = column;
        }
        while (j < columns) {
            if (values[j] == null && (dividing || pivot[j] == null)) {
                int from = j, end = from + budget.scanBatch(columns - from);
                do j++; while (j < end && values[j] == null && (dividing || pivot[j] == null));
                budget.operations(SCAN, 0, j - from);
                if (budget.yieldRequested()) return;
                continue;
            }
            BigInteger value = coefficient(values, j), above = coefficient(pivot, j);
            int bits = Math.max(value.bitLength(), above.bitLength());
            budget.operation(INTEGER, Math.max(bits, dividing ? gcd.bitLength()
                    : Math.max(factor.bitLength(), pivot[column].bitLength())));
            if (dividing) value = value.divide(gcd);
            else {
                value = value.multiply(pivot[column]).subtract(above.multiply(factor));
                if (!gcd.equals(BigInteger.ONE)) gcd = gcd.gcd(value);
            }
            if (!put(values, j++, value) || budget.yieldRequested()) return;
        }
        if (!dividing && gcd.compareTo(BigInteger.ONE) > 0) {
            dividing = true;
            j = column;
            return;
        }
        dividing = false;
        factor = null;
        row++;
    }

    private void solve() {
        if (vector == null) {
            if (free == columns) { done = true; return; }
            budget.operation(SCAN, 0);
            if (nextPivot < rank && pivots[nextPivot] == free) {
                nextPivot++;
                free++;
                return;
            }
            if (!reserve(rowBytes(columns, 1))) return;
            vector = new BigInteger[columns];
            filled = 0;
        }
        if (filled < columns) {
            filled = initialize(vector, filled, budget);
            if (filled != columns) return;
            vector[free++] = BigInteger.ONE;
            row = rank - 1;
            if (budget.yieldRequested()) return;
        }
        if (row < 0) {
            basis.add(vector);
            vector = null;
            return;
        }
        int pivot = pivots[row];
        BigInteger divisor = matrix[row][pivot];
        if (sum == null) {
            j = pivot + 1;
            sum = BigInteger.ZERO;
        }
        if (scale == null) {
            while (j < columns) {
                var values = matrix[row];
                if (values[j] == null || vector[j].signum() == 0) {
                    int from = j, end = from + budget.scanBatch(columns - from);
                    do j++; while (j < end && (values[j] == null || vector[j].signum() == 0));
                    budget.operations(SCAN, 0, j - from);
                } else {
                    budget.operation(INTEGER, Math.max(values[j].bitLength(), vector[j].bitLength()));
                    sum = sum.add(values[j].multiply(vector[j]));
                    j++;
                }
                if (budget.yieldRequested()) return;
            }
            budget.operation(INTEGER, Math.max(divisor.bitLength(), sum.bitLength()));
            BigInteger common = divisor.gcd(sum);
            scale = divisor.abs().divide(common);
            // Divide before scaling. The signed pivot times this value
            // cancels the sum of the scaled, already solved coordinates.
            sum = sum.divide(common);
            if (divisor.signum() > 0) sum = sum.negate();
            j = scale.equals(BigInteger.ONE) ? columns : pivot + 1;
        }
        while (j < columns) {
            budget.operation(INTEGER, Math.max(vector[j].bitLength(), scale.bitLength()));
            if (!put(vector, j, vector[j].multiply(scale))) return;
            j++;
            if (budget.yieldRequested()) return;
        }
        if (!put(vector, pivot, sum)) return;
        scale = sum = null;
        row--;
    }

    @Override public void close() {
        budget.release(memory);
        memory = 0;
    }
}
