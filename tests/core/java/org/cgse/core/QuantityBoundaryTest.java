// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;

/** The exact last supplier of the target has already contributed to its upper
 * bound. No later supplier of an unrelated item can change that bound. */
public final class QuantityBoundaryTest {
    private static final long LARGE = 1_000_000, MEMORY = 16L << 20;
    private static GraphRecipe<String> press(String id, String source, String out) {
        return new GraphRecipe<>(id,id,List.of(new GraphRecipe.Slot<>(source,1)),Map.of(out,1L));
    }

    public static void main(String[] args) {
        interruptedCompilation();
        cutCoordinates();
        for (int tail : new int[]{0, 127}) {
            var rows = new ArrayList<GraphRecipe<String>>();
            rows.add(press("plate", "ore", "T"));
            for (int i = 0; i < tail; i++) rows.add(press("side" + i, "ore", "X" + i));
            long work = proof(rows, LARGE, false);
            proof(rows, work, false);
            proof(rows, work - 1, true);
            // Adding a late, actually funded alternative invalidates the deficit.
            rows.add(press("spare", "dust", "T"));
            var b = budget(LARGE);
            var q = new QuantityAnalysis<>(new GraphCompiler<>(rows), "T", 1, Map.of("dust", 1L),
                    Set.of(), Map.of(), Set.of(), b);
            try {
                while (!q.step()) {}
                if (q.blocked()) throw new AssertionError("Ignored a late supplier");
            } finally {
                q.discard();
                if (b.reservedBytes() != 0) throw new AssertionError("Retained aggregate analysis");
            }
        }
    }

    private static void interruptedCompilation() {
        var seeds = new LinkedHashMap<String, Long>();
        for (int i = 0; i < 1024; i++) seeds.put("kept" + i, 1L);
        var stock = new LinkedHashMap<>(seeds);
        stock.put("ore", 2L);
        var c = new GraphCompiler<>(List.of(press("end", "ore", "T")));
        for (boolean interrupt : List.of(true, false)) {
            var b = budget(LARGE);
            var q = new QuantityAnalysis<>(c, "T", 2, stock, Set.of(), seeds, Set.of(), b, true);
            try {
                boolean done;
                do {
                    long start = b.threadTicks();
                    long prior = b.compilationWork();
                    done = CountFrontierChecks.visit(b, 1, q::step);
                    if (b.compilationWork() > prior + 2)
                        throw new AssertionError("Quantity model drained a full compilation on its first turn");
                    if (interrupt && b.compilationWork() != 0) {
                        if (done || b.threadTicks() <= start) throw new AssertionError("No partial model");
                        b.cancel();
                        q.step();
                        throw new AssertionError("Missed cancellation");
                    }
                } while (!done);
                if (interrupt || q.blocked()) throw new AssertionError("Failed to preserve the opening inventory");
            } catch (java.util.concurrent.CancellationException stopped) {
                if (!interrupt || !b.explicitlyCancelled()) throw stopped;
            } finally {
                q.discard();
                if (b.reservedBytes() != 0) throw new AssertionError("Retained quantity model");
            }
        }
    }

    private static void cutCoordinates() {
        // Backward discovery always puts the root first. In catalog order
        // the inaccessible supplier can be on either side of both live rows.
        var rows = new ArrayList<>(List.of(press("dead", "absent", "B"),
                press("last", "B", "T"), press("feed", "ore", "B"), press("noise", "absent", "Z")));
        for (int seed = 0; seed < 24; seed++) {
            Collections.shuffle(rows, new Random(seed));
            var c = new GraphCompiler<>(rows);
            for (var omit : List.of(Set.<String>of(), Set.of("dead"), Set.of("feed"))) {
                var b = budget(LARGE);
                var q = new QuantityAnalysis<>(c, "T", 2, Map.of("ore", 2L), Set.of(), Map.of(), omit, b, true);
                try {
                    while (!CountFrontierChecks.visit(b, 1, q::step)) {}
                    if (q.blocked() != omit.contains("feed")) throw new AssertionError("Swapped startup cut " + seed);
                } finally {
                    q.discard();
                    if (b.reservedBytes() != 0) throw new AssertionError("Retained cut rows");
                }
            }
        }
    }

    private static PlanningBudget budget(long units) {
        return new PlanningBudget(0, units, LARGE, 0, MEMORY, () -> false, () -> 1L);
    }

    private static long proof(List<GraphRecipe<String>> rows, long units, boolean shortByOne) {
        var b = budget(units);
        var owner = new GraphPlanningWork<>(new GraphCompiler<>(rows), "T", 1, Map.<String,Long>of(),
                false, false, b).missingPreview(false);
        try {
            while (!owner.step()) {}
            var result = owner.result().status();
            if (shortByOne) {
                if (result.stop() != PlanningStatus.Stop.SEARCH_LIMIT || owner.originalProofComplete())
                    throw new AssertionError("Unpaid proof " + result);
            } else if (result.proof() != PlanningStatus.Proof.INFEASIBLE || !owner.originalProofComplete())
                throw new AssertionError("Lost proof at " + units + ": " + result);
            return b.searchWork();
        } finally {
            owner.close();
            if (b.reservedBytes() != 0) throw new AssertionError("Retained order");
        }
    }
}
