// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;
import static org.cgse.core.AnytimeCaptureChecks.*;

/** Root handoff after a paid event but before the next owner turn. */
public final class GraphResultRetentionTest {
    private static GraphRecipe<String> producer(String input) {
        return new GraphRecipe<>(input, input, List.of(new GraphRecipe.Slot<>(input, 1)), Map.of("T", 1L));
    }

    private static void trial(String mode) {
        boolean scoped = mode.endsWith("Restricted");
        boolean archive = mode.startsWith("options");
        boolean bound = mode.startsWith("price");
        boolean seed = bound || mode.equals("quantities");
        var c = new GraphRecipe<>("catalyst", "catalyst", List.of(new GraphRecipe.Slot<>("S", 8),
                new GraphRecipe.Slot<>("R", 1)), Map.of("T", 1L, "S", 8L));
        var main = producer("A");
        var one = producer("B");
        var two = producer("C");
        var inputs = archive ? Map.<String, Long>of() : seed ? Map.of("S", 8L, "R", 1L) : Map.of("A", 1L, "B", 1L, "C", 1L);
        var b = new PlanningBudget(0, 2_000_000, 2_000_000, 8192, 64L << 20, () -> false, System::nanoTime);
        var compiler = new GraphCompiler<>(seed ? List.of(c) : List.of(main, one, two));
        var work = new GraphPlanningWork<>(compiler, "T", 1, inputs, Set.of(), Map.of(), seed, true, b,
                scoped ? GraphMode.ACYCLIC : GraphMode.FULL);
        try {
            work.catalysts(CatalystPolicy.MINIMAL);
            // Real competing raw supplies give an archive whose verified
            // prefix is visible before the third source has been accepted.
            GraphPlan<String> seen;
            for (;;) {
                boolean done = work.step();
                seen = work.latest().plan();
                if (archive && seen != null && !seen.alternatives().isEmpty()) break;
                if (seed && seen != null && seen.seedOptimality() != null &&
                        seen.seedOptimality().cardinalityProven() &&
                        seen.seedOptimality().quantitiesParetoProven() != bound) break;
                if (done) {
                    require(!archive && !seed && work.result().status().executable(), "lost observable handoff " + mode);
                    seen = work.result();
                    break;
                }
            }
            replay(seen, inputs, "T");
            var stop = new PlanningBudget.Exhausted(PlanningStatus.Stop.SEARCH_LIMIT);
            b.charge(b.remainingWork());
            long before = b.nodes();
            var answer = work.limited(stop);
            require(PlanRetention.sameWitness(seen, answer), "changed retained witness");
            replay(answer, inputs, "T");
            if (archive) {
                require(seen.alternatives().size() == 1 && answer.alternatives().size() == 1 &&
                        PlanRetention.sameWitness(seen.alternatives().get(0), answer.alternatives().get(0)),
                        "lost checked prefix or admitted pending suffix");
                require(!answer.alternatives().get(0).missingExact().equals(answer.missingExact()),
                        "duplicate option");
                replay(answer.alternatives().get(0), inputs, "T");
            } else require(answer.status().executable(), "lost funded result");
            if (seed && (answer.seedOptimality() == null || !answer.seedOptimality().cardinalityProven() ||
                    answer.seedOptimality().quantitiesParetoProven() == bound))
                throw new AssertionError("lost or widened a seed certificate: " + answer.seedOptimality());
            var second = work.limited(new PlanningBudget.Exhausted(PlanningStatus.Stop.MEMORY_LIMIT));
            if (answer != second || work.result() != answer || !work.step() || b.nodes() != before)
                throw new AssertionError("terminal answer recomputed, charged, or changed on reread");
        } finally { work.close(); }
        if (b.reservedBytes() != 0 || compiler.cacheMetrics().activeSearches() != 0) throw new AssertionError("leak");
    }

    public static void main(String[] args) {
        for (String mode : args.length == 0 ? new String[]{"options", "optionsRestricted", "price",
                "quantities", "finished", "finishedRestricted"} : args) trial(mode);
    }
}
