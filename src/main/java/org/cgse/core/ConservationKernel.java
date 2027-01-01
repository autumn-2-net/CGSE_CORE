// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** Completed structural nullspace; never a cached stock or feasibility conclusion. */
final class ConservationKernel<K> {
    static final long MAX_BYTES = 256L << 10;
    private final List<K> keys;
    private final ConservationRay[] vectors;
    final long bytes, weight;
    // Each elimination vector has a private positive free coordinate.
    // If all coefficients are nonnegative, these vectors generate the
    // entire nonnegative nullspace cone in any column order.
    // Indeed the coefficient of each ray is fixed by its own free
    // coordinate. A positive deficit of a nonnegative combination implies
    // a positive deficit of at least one ray, also with external keys.
    private final boolean portable;

    private ConservationKernel(Capture<K> capture) {
        keys = capture.keys;
        vectors = capture.vectors;
        bytes = capture.bytes;
        portable = capture.portable;
        weight = keys.size() + capture.cells;
    }

    // Each ray is immutable before it reaches the cache. Staging only
    // copies references. Residency also includes the retained coefficients.
    static long workspace(int columns, int rows) {
        return 192L + 16L * columns + 8L * rows;
    }

    /** One writer owns the compiler's bounded cache workspace. Only the
     * finished copy crosses attempts, never the elimination or its ledger. */
    static final class Capture<K> implements AutoCloseable {
        private final List<K> order;
        private final List<ConservationRay> source;
        private final java.util.function.Consumer<ConservationKernel<K>> publish;
        private List<K> keys;
        private ConservationRay[] vectors;
        private long bytes, cells;
        private int row, column;
        private boolean portable = true, done;

        Capture(List<K> order, List<ConservationRay> source, java.util.function.Consumer<ConservationKernel<K>> publish) {
            this.order = order;
            this.source = source;
            this.publish = publish;
        }

        boolean step(PlanningBudget budget) {
            if (done) return true;
            int n = order.size();
            if (keys == null) {
                bytes = workspace(n, source.size());
                if (bytes > MAX_BYTES) return finish(null);
                keys = new ArrayList<>(n);
                vectors = new ConservationRay[source.size()];
            }
            while (keys.size() < n) {
                if (!budget.tryCacheScan(1)) return finish(null);
                keys.add(order.get(keys.size()));
                if (budget.yieldRequested()) return false;
            }
            while (row < source.size()) {
                var values = source.get(row);
                if (values.width() != n || n == 0) return finish(null);
                if (column == 0) {
                    bytes += ConservationRay.bytes(n, values.size());
                    if (bytes > MAX_BYTES) return finish(null);
                    cells += values.size();
                }
                while (column < values.size()) {
                    if (!budget.tryCacheScan(1)) return finish(null);
                    var value = values.weight(column);
                    if (value != BigInteger.ZERO && value != BigInteger.ONE && value != BigInteger.TWO &&
                            value != BigInteger.TEN) {
                        bytes += 56L + 4L * ((value.bitLength() + 31L) / 32);
                        if (bytes > MAX_BYTES) return finish(null);
                    }
                    portable &= value.signum() >= 0;
                    column++;
                    if (budget.yieldRequested()) return false;
                }
                column = 0;
                vectors[row++] = values;
            }
            return finish(new ConservationKernel<>(this));
        }

        private boolean finish(ConservationKernel<K> kernel) {
            done = true;
            publish.accept(kernel);
            return true;
        }

        @Override public void close() {
            if (!done) finish(null);
        }
    }

    int rows() { return vectors.length; }
    int columns() { return keys.size(); }
    boolean portable() { return portable; }
    K key(int column) { return keys.get(column); }

    // No caller can mutate a row shared with a second search or another order.
    ConservationRay row(int row) { return vectors[row]; }
}
