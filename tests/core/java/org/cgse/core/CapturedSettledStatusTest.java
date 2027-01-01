// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;

import static org.cgse.core.AnytimeCaptureChecks.*;

/** The first checked answer must survive a resource stop without losing
 * a certificate or inheriting claims from a restricted model. */
public final class CapturedSettledStatusTest {
    private static CapturedRecipe.Input<String> input(String key, long n) {
        return new CapturedRecipe.Input<>(n, List.of(
                new CapturedRecipe.Candidate<>(new CapturedRecipe.Amount<>(key, 1), null, false)));
    }

    private static boolean trial(boolean paid, GraphMode mode,
                                 PlanningStatus.Stop stop) {
        var b = new PlanningBudget(0, 1_000_000, 1_000_000, 8192, 32L << 20,
                () -> false, System::nanoTime);
        var r = new CapturedRecipe<>(List.of(input("raw", 1)), List.of(
                new CapturedRecipe.Amount<>("goal", 1)), false, false);
        var catalog = new CapturedCatalog<>(List.of(new CapturedCatalog.Entry<>("make", "make", r)), true);
        var stock = paid ? Map.of("raw", 2L) : Map.<String, Long>of();
        try (var owner = catalog.begin("goal", 2, stock, false, true, b)
                .graphMode(mode).catalysts(CatalystPolicy.MINIMAL)) {
            while (owner.latest().plan() == null) {
                if (owner.step() && owner.latest().plan() == null) throw new AssertionError("No paid answer");
            }
            var original = owner.latest().plan();
            replay(original, stock, "goal", 2);
            require(owner.coverage().complete(), "Missing captured rows");
            long before = b.nodes();
            if (stop == null) while (!owner.step()) { }
            else owner.limited(new PlanningBudget.Exhausted(stop));
            var receipt = owner.result();
            var answer = receipt.plan();
            boolean same = answer.status().stop() == (original.status().run() == PlanningStatus.Run.FINISHED ? original.status().stop() :
                    stop == null ? PlanningStatus.Stop.COMPLETED : stop) &&
                    answer.status().plan() == original.status().plan() && answer.status().proof() == original.status().proof() &&
                    Objects.equals(answer.seedOptimality(), original.seedOptimality());
            if (answer.status().executable() != paid || !answer.initial().equals(Map.of("raw", 2L)) ||
                    !answer.missing().equals(paid ? Map.of() : Map.of("raw", 2L)) ||
                    !answer.patternTimes().equals(original.patternTimes()) ||
                    !answer.patternTimesExact().values().stream().reduce(java.math.BigInteger.ZERO,
                            java.math.BigInteger::add).equals(java.math.BigInteger.TWO))
                throw new AssertionError("wrong execution or invoice");
            replay(answer, stock, "goal", 2);
            if (!receipt.coverage().complete() || owner.originalProofComplete() != (!paid && mode == GraphMode.FULL))
                throw new AssertionError("scope mismatch");
            if (mode == GraphMode.ACYCLIC && (answer.seedOptimality() != null ||
                    (paid ? answer.status().plan() != PlanningStatus.Plan.FUNDED : !answer.status().conditionalPreview())))
                throw new AssertionError("restricted proof escaped");
            if (stop != null && b.nodes() != before) throw new AssertionError("charged after cut");
            if (owner.limited(new PlanningBudget.Exhausted(PlanningStatus.Stop.TIMEOUT)) != receipt)
                throw new AssertionError("receipt replaced");
            if (!same) throw new AssertionError(mode + " " + stop + " " + original.status() + " -> " + answer.status());
            return same;
        } finally {
            if (b.reservedBytes() != 0) throw new AssertionError("workspace leak " + b.reservedBytes());
        }
    }

    private static void seedCheck(boolean optimized, PlanningStatus.Stop stop) {
        var b = budget(2_000_000, 2_000_000);
        var make = new CapturedRecipe<>(List.of(input("S", 8), input("R", 1)), List.of(
                new CapturedRecipe.Amount<>("T", 1), new CapturedRecipe.Amount<>("S", 8)), false, false);
        var catalog = new CapturedCatalog<>(List.of(new CapturedCatalog.Entry<>("make", "make", make)), true);
        var stock = Map.of("R", 1L, "S", 8L);
        try (var w = catalog.begin("T", 1, stock, true, true, b)
                .graphMode(GraphMode.FULL).catalysts(CatalystPolicy.MINIMAL)) {
            GraphPlan<String> paid;
            for (;;) {
                boolean done = w.step();
                paid = w.latest().plan();
                if (paid != null && (!optimized || paid.seedOptimality() != null &&
                        paid.seedOptimality().cardinalityProven())) break;
                if (done) throw new AssertionError("No checked seed answer");
            }
            require(w.coverage().complete(), "Seed model incomplete");
            replay(paid, stock, "T");
            long before = b.threadTicks();
            if (stop == null) while (!w.step()) {}
            else w.limited(new PlanningBudget.Exhausted(stop));
            var answer = w.result().plan();
            replay(answer, stock, "T");
            require(answer.status().executable() && paid.status().executable() && PlanRetention.sameWitness(answer, paid),
                    "Same complete domain lost paid execution");
            if (stop == null) {
                require(answer.seedOptimality() != null && answer.seedOptimality().cardinalityProven() &&
                        answer.seedOptimality().quantitiesParetoProven(), "Unfinished seed control");
            } else {
                require(before == b.threadTicks() && answer.status().stop() == stop && answer.status().plan() == paid.status().plan() &&
                        Objects.equals(answer.seedOptimality(), paid.seedOptimality()), "Interrupted seed claim changed");
            }
        } finally { clean(b); }
    }

    public static void main(String[] args) {
        seedCheck(false, null);
        for (boolean optimized : List.of(false, true))
            for (var stop : List.of(PlanningStatus.Stop.SEARCH_LIMIT, PlanningStatus.Stop.MEMORY_LIMIT,
                    PlanningStatus.Stop.TIMEOUT)) seedCheck(optimized, stop);
        int changed = 0;
        for (boolean paid : new boolean[]{true, false})
            for (var mode : GraphMode.values())
                for (var stop : new PlanningStatus.Stop[]{null, PlanningStatus.Stop.SEARCH_LIMIT,
                        PlanningStatus.Stop.MEMORY_LIMIT, PlanningStatus.Stop.TIMEOUT})
                    if (!trial(paid, mode, stop)) changed++;
        if (changed != 0) throw new AssertionError("paid child strength changed " + changed + " times");
    }
}
