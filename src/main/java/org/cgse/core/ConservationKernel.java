// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** Completed structural nullspace; never a cached stock or feasibility conclusion. */
final class ConservationKernel<K> {
    static final long MAX_BYTES = 256L << 10;
    private final List<K> keys;
    private final BigInteger[][] vectors;
    final long bytes, weight;
    // Each elimination vector has a private positive free coordinate.
    // If all coefficients are nonnegative, these vectors generate the
    // entire nonnegative nullspace cone in any column order.
    // Indeed the coefficient of each ray is fixed by its own free
    // coordinate. A positive deficit of a nonnegative combination implies
    // a positive deficit of at least one ray, also with external keys.
    private final boolean portable;

    private ConservationKernel(List<K> keys, BigInteger[][] vectors, long bytes, boolean portable) {
        this.keys = List.copyOf(keys);
        this.vectors = vectors;
        this.bytes = bytes;
        this.portable = portable;
        weight = keys.size() * (1L + vectors.length);
    }

    static <K> ConservationKernel<K> capture(List<K> keys, List<BigInteger[]> source, PlanningBudget budget) {
        int n = keys.size();
        // The compiler reserves a separate preparation workspace. Neither its
        // memory nor these scans borrow from the current order's solver quota.
        long bytes = 192L + 16L * n + 32L * source.size();
        if (bytes > MAX_BYTES) return null;
        for (var vector : source) {
            if (vector.length != n) return null;
            if (!budget.tryCacheScan(n)) return null;
            for (var value : vector) bytes += 48L + 4L * ((value.bitLength() + 31L) / 32);
            if (bytes > MAX_BYTES) return null;
        }
        var vectors = new BigInteger[source.size()][];
        boolean portable = true;
        for (int i = 0; i < source.size(); i++) {
            if (!budget.tryCacheScan(n)) return null;
            vectors[i] = source.get(i).clone();
            for (var value : vectors[i]) portable &= value.signum() >= 0;
        }
        if (!budget.tryCacheScan(n)) return null;
        return new ConservationKernel<>(keys, vectors, bytes, portable);
    }

    int rows() { return vectors.length; }
    int columns() { return keys.size(); }
    boolean portable() { return portable; }
    K key(int column) { return keys.get(column); }

    // No caller can mutate a row shared with a second search or another order.
    BigInteger value(int row, int column) { return vectors[row][column]; }
}
