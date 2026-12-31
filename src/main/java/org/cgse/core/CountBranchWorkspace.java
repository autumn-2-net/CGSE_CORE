// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

/** Estimates branch-owned storage. Propagation, elimination, LP, scheduling
 * and optional caches have their own reservations in the same ledger. */
final class CountBranchWorkspace {
    private CountBranchWorkspace() {}

    // A 16 KiB page avoids reserving for every edge and every new binding.
    private static long pages(long bytes) {
        return (bytes + 16_383L) & ~16_383L;
    }

    // A replay cursor has no LP, propagation rows, incumbent domains or
    // child bounds. A leased schedule still pays for its vector. Lifted
    // vectors can outlive their producer. Allow one reference, BigInteger
    // and short limb array per column. additional() prices the word itself.
    static long replay(int detachedColumns) {
        return pages((128L << 10) + 64L * detachedColumns);
    }

    static long model(RecipeCountModel<?> model, int guards) {
        long n = model.recipes.size(), keys = model.keys.size();
        long rows = model.constraints.size() + (long) guards;
        // Allow half the fixed space for small words. The remainder covers
        // branch state, snapshots and scratch. Count vectors, material maps,
        // row references and physical ports scale with the original model.
        long bytes = (128L << 10) + 1536L * n + 768L * keys + 192L * rows +
                64L * (model.incidences + n + keys);
        return pages(bytes);
    }

    // The binding cursor prices the actual word before each visit, starting
    // with the root at handoff. The count vector bounds production, not the
    // size of its encoding. In particular Repeat uses one edge to its body.
    static long additional(AllocationSearch.Candidate<?> candidate, int columns, long materials) {
        // An identity-shared child occupies a slot at each occurrence.
        long word = 192L * candidate.pendingNodes() + 16L * candidate.pendingEdges() +
                64L * candidate.pendingLeaves();
        // The closure already owns the full index. Only selected bindings
        // and the active material maps belong to this replay.
        long bindings = 512L * columns + 1024L * materials;
        long fold = candidate.computation == null ? 0 : candidate.computation.suspendedBytes();
        long bytes = (16L << 10) + word + bindings + fold;
        return Math.max(0L, pages(bytes) - (64L << 10));
    }

    static long retained(AllocationSearch.Candidate<?> assembly, long edges) {
        // The candidate already counted distinct nodes and exact plan maps.
        // Include the preference, receipt and sequence slots in the handoff.
        return pages((16L << 10) + assembly.witnessBytes() + 16L * edges);
    }
}
