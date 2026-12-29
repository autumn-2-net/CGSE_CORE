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

    private static PlanningBudget budget(long units) {
        return new PlanningBudget(0, units, LARGE, 0, MEMORY, () -> false, () -> 1L);
    }

    private static long proof(List<GraphRecipe<String>> rows, long units, boolean shortByOne) {
        var b = budget(units);
        var owner = new GraphPlanningWork<>(new GraphCompiler<>(rows), "T", 1, Map.<String,Long>of(),
                false, false, b).missingPreview(false);
        try {
            while (!owner.step()) {}
            var result = owner.result().result();
            if (shortByOne) {
                if (result != GraphPlan.Result.SEARCH_LIMIT || owner.originalProofComplete())
                    throw new AssertionError("Unpaid proof " + result);
            } else if (result != GraphPlan.Result.INFEASIBLE || !owner.originalProofComplete())
                throw new AssertionError("Lost proof at " + units + ": " + result);
            return b.searchWork();
        } finally {
            owner.close();
            if (b.reservedBytes() != 0) throw new AssertionError("Retained order");
        }
    }
}
