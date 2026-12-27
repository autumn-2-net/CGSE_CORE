// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;

/** Production contract accepts the funded single-growth witness. A singleton
 * SCC is not an infeasibility certificate if a gross-production turn exists. */
public final class GrowthInventoryTest {
    static PlanningBudget budget(boolean next) {
        return new PlanningBudget(0, 1_000_000, 1_000_000, 0, 128L << 10, () -> false, System::nanoTime, next);
    }

    public static void main(String[] args) {
        if (args.length == 0) {
            main(new String[]{"next"});
            main(new String[]{"legacy"});
            return;
        }
        boolean next = args.length == 0 || !args[0].equals("legacy");
        var grow = new GraphRecipe<>("grow", "grow", List.of(new GraphRecipe.Slot<>("T", 1),
                new GraphRecipe.Slot<>("ore", 1)), Map.of("T", 2L));
        var traps = new ArrayList<String>();
        for (boolean preserve : new boolean[]{false, true}) for (int n : new int[]{1,2,4}) {
            var stock = Map.of("T", preserve ? 2L : 1L, "ore", (long) n);
            var seeds = preserve ? Map.of("T", 1L) : Map.<String,Long>of();
            long target = n + 1;
            // Unit pushes return 2T after spending T,ore. Removing any push
            // breaches target+reserve. Check the production gate, too.
            long t = stock.get("T"), ore = stock.get("ore");
            for (int i=0; i<n; i++) {
                if (--t < 0 || --ore < 0) throw new AssertionError("inventory");
                t += 2;
            }
            if (t != target + (preserve ? 1 : 0) || ore != 0) throw new AssertionError("bookkeeping");
            var wb = budget(next);
            try (var c = new AllocationSearch.Candidate<>(new PlanStep.Batch("grow", n), Map.of("grow",grow),
                    "T", target, stock, seeds, Set.of(), preserve, true, false, wb, System.nanoTime()).productionContract(seeds)) {
                while (!c.step()) {}
                if (c.plan == null || !c.plan.feasible()) throw new AssertionError("witness declined " + n + " " + preserve);
                PlanVerifier.verify(c.plan);
            }
            if (wb.reservedBytes() != 0) throw new AssertionError("witness memory");
            for (boolean preview : new boolean[]{false, true}) {
                var b = budget(next);
                var w = new GraphPlanningWork<>(new GraphCompiler<>(List.of(grow)), "T", target, stock,
                        Set.of(), seeds, preserve, true, b, GraphMode.FULL).missingPreview(preview); try {
                    while (!w.step()) {}
                    var p = w.result();
                    var status = "next=" + next + " preserve=" + preserve + " n=" + n + " preview=" + preview + " " +
                        p.result() + " proof=" + w.originalProofComplete() + " missing=" + p.missingExact() +
                        " work=" + b.nodes() + " " + b.failureDetail();
                    if (!p.feasible()) traps.add(status);
                    else PlanVerifier.verify(p);
                } finally { w.close(); }
                if (b.reservedBytes() != 0) throw new AssertionError("planning memory");
            }
        }
        if (!traps.isEmpty()) throw new AssertionError("Lost independently accepted growth plans " + traps);
    }
}
