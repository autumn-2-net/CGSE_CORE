// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;
import java.util.*;

/** A first missing prerequisite is already a conclusive negative in an
 * optimistic closure. The remaining prerequisites cannot undo that fact. */
public final class StockClosureCutTest {
    private static PlanningBudget budget(long work) {
        return new PlanningBudget(0, work, 2_000_000, 0, 64L << 20, () -> false, System::nanoTime);
    }
    private static void direct(boolean targetAbsent) {
        var required = new LinkedHashSet<String>();
        for (int i=0; i<24; i++) required.add("X"+i);
        var b=budget(1);
        var compiler = new GraphCompiler<String>(List.of());
        var stock = targetAbsent ? Map.<String,Long>of() : Map.of("T",1L);
        try (var closure = new MissingStockAnalysis<>(compiler,"T",stock,Set.of(),required,Set.of(),false,b)) {
            try {
                while (!closure.step()) {}
                if (!closure.blocked()) throw new AssertionError("closed without blocker");
            } catch (PlanningBudget.Exhausted stop) {
                throw new AssertionError("continued after the first blocker, targetAbsent=" + targetAbsent, stop);
            }
        }
        if (b.reservedBytes()!=0) throw new AssertionError("closure leak");
    }
    private static GraphRecipe<String> arc(String id,String from,String to,long n) {
        return new GraphRecipe<>(id,id,List.of(new GraphRecipe.Slot<>(from,1)),Map.of(to,n));
    }
    private static void upstream(boolean natural) {
        long exact = probe(natural, 2_000_000);
        // A conclusion reached on the last allowed unit is still conclusive
        // even though the other funding and certificate paths have no work.
        probe(natural, exact);
    }

    private static long probe(boolean natural, long limit) {
        // Nonnegative net production, impossible to start. All K_i are
        // available both initially and at completion, independently of X.
        var compiler = new GraphCompiler<>(List.of(arc("grow","X","X",2),arc("make","X","T",1)));
        var stock = new LinkedHashMap<String,Long>();
        for (int i=0;i<32;i++) stock.put("K"+i,1L);
        var b = budget(limit);
        if (natural) {
            var work = new GraphPlanningWork<>(compiler, "T", 1, stock, Set.of(), stock, false, true, b)
                    .missingPreview(false);
            try {
                while (!work.step()) {}
                if (work.result().status().proof() != PlanningStatus.Proof.INFEASIBLE || !work.originalProofComplete())
                    throw new AssertionError("lost activation proof during seed checks");
            } finally {
                work.close();
            }
        } else {
            var quantities = new QuantityAnalysis<>(compiler, "T", 1, stock, Set.of(), stock, Set.of(), b, true);
            try {
                while (!quantities.step()) {}
                if (!quantities.blocked()) throw new AssertionError("missing starter did not block quantity analysis");
            } finally {
                quantities.discard();
            }
        }
        if (b.reservedBytes()!=0) throw new AssertionError("owner leak "+b.reservedBytes());
        return b.searchWork();
    }

    public static void main(String[] args) {
        for (String test : args.length == 0 ? new String[] { "target", "seed", "quantity", "natural" } : args) switch (test) {
            case "target" -> direct(true);
            case "seed" -> direct(false);
            case "quantity" -> upstream(false);
            case "natural" -> upstream(true);
            default -> throw new IllegalArgumentException(args[0]);
        }
    }
}
