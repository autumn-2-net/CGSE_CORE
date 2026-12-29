// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

/** One resumable descriptor per immutable declared view. A workspace
 * refusal is a wake-up condition only, never a negative conclusion. */
final class CountPackingAdmission implements AutoCloseable {
    private boolean unsupported;
    private CountPackingStructure structure;
    private CountPackingStructure.Builder builder;
    private long retryBytes;

    static long workspace(CountPackingStructure s) {
        int n = s.columns.length, m = s.matrix.length;
        return s.span == null ?
                8192L + 128L * s.lower.length + 64L * (m + 3) * (n + m + 2L) :
                4096L + 80L * n + 64L * m + 8L * m * (n + m);
    }

    static long table(int n, int m) { return (long) m * (n + m) / 4 + n + m; }

    boolean reserve(PlanningBudget budget, long bytes, long held) {
        if (budget.tryReserveSpare(bytes)) return true;
        retryBytes = held + bytes;
        return false;
    }

    void publish(CountPackingStructure result) { structure = result; }
    boolean preparing() { return builder != null; }

    CountPackingStructure resolve(CountModelViews.View view, CountModelViews.Domains domains, PlanningBudget budget) {
        if (structure != null) return structure;
        if (unsupported || budget.availableBytes() < retryBytes) return null;
        retryBytes = 0;
        if (builder == null) builder = new CountPackingStructure.Builder(view, domains, budget, this);
        boolean paused = false;
        try {
            if (!builder.step()) {
                paused = true;
                return null;
            }
            unsupported = structure == null && retryBytes == 0;
            return structure;
        } finally {
            if (!paused) {
                builder.close();
                builder = null;
            }
        }
    }

    CountPackingCore start(PlanningBudget budget, long quantum) {
        if (structure == null || budget.availableBytes() < retryBytes) return null;
        retryBytes = 0;
        return CountPackingCore.create(structure, budget, quantum, false, this);
    }

    long retryBytes() { return retryBytes; }

    @Override public void close() {
        if (builder != null) builder.close();
        builder = null;
        if (structure != null) structure.close();
        structure = null;
    }
}
