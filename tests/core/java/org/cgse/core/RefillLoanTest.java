// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Returned inputs in a replacement word have their own startup contract. */
public final class RefillLoanTest {
    private static PlanningBudget budget(long work) {
        return new PlanningBudget(0, work, work, 8192, 16L << 20, () -> false, System::nanoTime, true);
    }

    private static GraphRecipe<String> row(String id, String input, Map<String, Long> output) {
        return new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>(input, 1L)), output);
    }

    private static void renewal(boolean spare, boolean reverse) {
        var outputs = Map.of("W", 1L, "T", 1L);
        var out = row("direct", "Z", outputs);
        var other = row("replacement", "X", Map.of("X", 1L, "W", 1L, "T", 1L));
        var rows = reverse ? List.of(out, other) : List.of(other, out);
        var b = budget(100_000);
        var stock = spare ? Map.of("X", 1L, "T", 1L) : Map.of("X", 1L);
        var planning = new GraphPlanningWork<>(
                new GraphCompiler<>(rows), "T", 1L, stock, Set.of(), Map.of("W", 1L), true, true, b)
                               .catalysts(CatalystPolicy.MINIMAL)
                               .missingPreview(true);
        try {
            while (!planning.step()) {
            }
            var plan = planning.result();
            PlanVerifier.verify(plan);
            if (!plan.feasible() || !plan.patternTimes().equals(Map.of(other.id(), 1L))
                    || !plan.initial().equals(Map.of("X", 1L)) || !plan.seeds().equals(Map.of("X", 1L, "W", 1L)))
                throw new AssertionError(plan.result() + " " + plan.seeds());
        } finally {
            planning.close();
            if (b.reservedBytes() != 0) throw new AssertionError("reservation leak");
        }
    }

    private static void receipt(boolean force) {
        var real = row("real", "X", Map.of("X", 1L, "T", 1L));
        var read = new GraphRecipe<>(
                "read", "read", List.of(new GraphRecipe.Slot<>(new String("X"), 1L, 0, true, true)), real.outputs());
        var b = budget(100_000);
        var planning = new GraphPlanningWork<>(
                new GraphCompiler<>(List.of(real, read)), "T", 1L, Map.of(), Set.of(), Map.of(), true, force, b)
                               .catalysts(CatalystPolicy.MINIMAL)
                               .missingPreview(true);
        try {
            while (!planning.step()) {
            }
            var plan = planning.result();
            PlanVerifier.verify(plan.fundedForVerification());
            var proof = plan.seedOptimality();
            if (!plan.missing().equals(Map.of("X", 1L)) || !plan.seeds().isEmpty()
                    || !plan.patternTimes().equals(Map.of("read", 1L)) || proof == null || !proof.cardinalityProven()
                    || !proof.quantitiesParetoProven())
                throw new AssertionError("lost unchanged seed certificate " + plan.seeds() + " " + proof);
        } finally {
            planning.close();
            if (b.reservedBytes() != 0) throw new AssertionError("reservation leak");
        }
    }

    private static void word(boolean live, boolean external, boolean count, long work) {
        var make = row("make", "A", Map.of("B", 1L));
        var back = row("back", "B", Map.of("A", 1L, "T", 1L));
        var falseLoop = row("inactive", "B", Map.of("B", 1L, "T", 1L));
        var spare = row("unused", "A", Map.of("A", 1L));
        var wide = PlanStep.repeat(
                new PlanStep.Sequence(List.of(new PlanStep.Batch("make", 1), new PlanStep.Batch("back", 1))),
                BigInteger.ONE.shiftLeft(90));
        var selected = new PlanStep.Sequence(List.of(new PlanStep.Batch("inactive", 0),
                new PlanStep.Repeat(new PlanStep.Batch("unused", 1), 0), new PlanStep.Repeat(wide, live ? 1 : 0),
                new PlanStep.Batch("make", 1), new PlanStep.Batch("back", 1)));
        var rows = Map.of("make", make, "back", back, "inactive", falseLoop, "unused", spare);
        var plan = new GraphPlan<>(
                "T", 1, true, selected, rows, Map.of("A", 1L), Map.of(), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
        if (count) plan.patternTimesExact();
        var summary = SequenceSummary.of(selected, rows);
        var b = budget(work);
        try (var trial = new SeedLoops.Word<>(plan, b)) {
            while (!trial.step(summary, external ? Set.of("A") : Set.of())) {
            }
            if (!trial.additional().equals(external ? Map.of() : Map.of("A", BigInteger.ONE)))
                throw new AssertionError("active circulation " + trial.additional());
            if (!count && plan.knownPatternTimes() != null) throw new AssertionError("materialized run counts");
        } catch (PlanningBudget.Exhausted limit) {
            if (work > 100) throw limit;
        } finally {
            if (b.reservedBytes() != 0) throw new AssertionError("reservation leak");
        }
    }

    private static void dormant() {
        var consume = row("draw", "X", Map.of("T", 1L));
        var refill = row("independent", "other", Map.of("X", 1L));
        var idle = row("idle", "X", Map.of("X", 1L));
        var rows = Map.of("draw", consume, "independent", refill, "idle", idle);
        var ordered = new PlanStep.Sequence(List.of(new PlanStep.Batch("draw", 1), new PlanStep.Batch("idle", 0),
                new PlanStep.Repeat(new PlanStep.Batch("idle", 1), 0), new PlanStep.Batch("independent", 1)));
        var p = new GraphPlan<>("T", 1, true, ordered, rows, Map.of("X", 1L, "other", 1L), Map.of(), Map.of(),
                GraphPlan.Result.FEASIBLE, 0, 0);
        var b = budget(5000);
        try (var trial = new SeedLoops.Word<>(p, b)) {
            var fold = SequenceSummary.of(ordered, rows);
            while (!trial.step(fold, Set.of())) {
            }
            if (!trial.additional().isEmpty())
                throw new AssertionError("dormant binding turned replenishment into a loop");
        } finally {
            if (b.reservedBytes() != 0) throw new AssertionError("retained inactive edge");
        }
        var index = new PlanCountComputation(ordered);
        Set<String> active;
        do {
            active = index.stepSupport(b);
        } while (active == null);
        if (!active.equals(Set.of("draw", "independent"))) throw new AssertionError(active);
        while (!index.step(b)) {
        }
        if (!index.result().equals(Map.of("draw", BigInteger.ONE, "independent", BigInteger.ONE)))
            throw new AssertionError("support disrupted execution multiplicities");
    }

    private static void unrelatedPrefix() {
        var f = RefillCompositeWordTest.fixture(2, 2, 2, 3, 2, 3, false, true, 0);
        var rows = new java.util.ArrayList<>(f.plan().recipes().values());
        rows.add(MissingMaterialExpansionTest.recipe("prep", Map.of("Y", 1L, "raw", 1L),
                Map.of("Y", 1L, "feed", 1L)));
        var stock = new java.util.HashMap<>(f.stock());
        stock.put("Y", 1L);
        var b = budget(1_000_000);
        try (var e = new MissingMaterialExpansion<>(new GraphCompiler<>(rows), f.plan(), stock, Set.of(),
                Set.of(), true, false, b)) {
            while (!e.step()) {
            }
            var plan = e.result();
            RefillWordPruningTest.literalVerify(plan, stock, Set.of());
            if (!Long.valueOf(4).equals(plan.seeds().get("A")) || !Long.valueOf(1).equals(plan.seeds().get("Y")))
                throw new AssertionError(plan.seeds() + " " + plan.missingExact());
        }
        if (b.reservedBytes() != 0) throw new AssertionError("prefix reservation leak");
    }

    public static void main(String[] args) {
        unrelatedPrefix();
        dormant();
        for (boolean flag : List.of(false, true)) {
            renewal(flag, true);
            renewal(flag, false);
            receipt(flag);
            for (boolean count : List.of(false, true)) {
                word(flag, true, count, 10000);
                word(flag, false, count, 10000);
                for (long cutoff = 1; cutoff < 36; cutoff++) word(flag, false, count, cutoff);
            }
        }
    }
}
