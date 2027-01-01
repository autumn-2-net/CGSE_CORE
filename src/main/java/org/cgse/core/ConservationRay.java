// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.Arrays;

/** Immutable once sealed. Omit column ids altogether for a full support. */
final class ConservationRay {
    private final int width;
    private final int[] indices;
    private final BigInteger[] values;

    private ConservationRay(int width, int size) {
        this.width = width;
        indices = width == size ? null : new int[size];
        values = new BigInteger[size];
    }

    static long bytes(int width, int size) {
        return 64L + 8L * size + (width == size ? 0 : 24L + 4L * size);
    }

    int width() { return width; }
    int size() { return values.length; }
    int column(int i) { return indices == null ? i : indices[i]; }
    BigInteger weight(int i) { return values[i]; }

    BigInteger get(int key) {
        int i = indices == null ? key : Arrays.binarySearch(indices, key);
        return i < 0 ? BigInteger.ZERO : values[i];
    }

    static final class Builder {
        private ConservationRay ray;
        private int used;

        Builder(int columns, int size) {
            ray = new ConservationRay(columns, size);
        }

        void append(int column, BigInteger value) {
            if (column < 0 || column >= ray.width || used > 0 && column <= ray.column(used - 1) || value.signum() == 0)
                throw new IllegalArgumentException("Out-of-order or zero conservation coefficient");
            if (ray.indices != null) ray.indices[used] = column;
            ray.values[used++] = value;
        }

        ConservationRay finish() {
            if (used != ray.size()) throw new IllegalStateException("Incomplete conservation ray");
            var result = ray;
            ray = null;
            return result;
        }
    }
}
