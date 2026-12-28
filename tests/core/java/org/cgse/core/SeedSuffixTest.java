// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;

/** A physical return and a tool read can compete at an intermediate predecessor. */
public final class SeedSuffixTest {
    private static final GraphRecipe<String> SOURCE = row("source", Map.of("B", 1L), Map.of("R", 1L));
    private static final GraphRecipe<String> OLD = row("old", Map.of("A", 1L, "R", 1L), Map.of("A", 1L, "T", 1L));

    private static GraphRecipe<String> row(String id, Map<String, Long> inputs, Map<String, Long> outputs) {
        var slots = new ArrayList<GraphRecipe.Slot<String>>();
        inputs.forEach((key, units) -> slots.add(new GraphRecipe.Slot<>(key, units)));
        return new GraphRecipe<>(id, id, slots, outputs);
    }

    private static GraphRecipe<String> tool(boolean extra) {
        var slots = new ArrayList<GraphRecipe.Slot<String>>();
        slots.add(new GraphRecipe.Slot<>("A", 1, 0, true, true));
        slots.add(new GraphRecipe.Slot<>("R", 1));
        if (extra) slots.add(new GraphRecipe.Slot<>("S", 1));
        return new GraphRecipe<>("read", "read", slots, OLD.outputs());
    }

    private static PlanStep original(long amount) {
        return new PlanStep.Repeat(new PlanStep.Sequence(List.of(
                new PlanStep.Batch("source", 1), new PlanStep.Batch("old", 1))), amount);
    }

    private static void challenge(boolean cash, boolean reverse, boolean extra) {
        long n = 3;
        var stock = new LinkedHashMap<String, Long>();
        stock.put("B", n);
        if (cash) stock.put("A", 1L);
        if (extra) stock.put("S", n);
        var bill = cash ? Map.<String, Long>of() : Map.of("A", 1L);
        var initial = new GraphPlan<>("T", n, true, original(n), Map.of("old", OLD, "source", SOURCE),
                Map.of("A", 1L, "B", n), Map.of("A", 1L), bill,
                cash ? GraphPlan.Result.FEASIBLE_NOT_PROVEN_OPTIMAL : GraphPlan.Result.MISSING_INPUT, 0, 0);
        PlanVerifier.verifyRuntimeInventory(initial.fundedForVerification());
        var copy = row("copy", OLD.inputs(), OLD.outputs());
        var rows = new ArrayList<>(List.of(OLD, copy, tool(extra), SOURCE));
        if (reverse) Collections.reverse(rows);
        var b = new PlanningBudget(0, 2_000_000, () -> false);
        try (var trial = new SeedOptimization<>(new GraphCompiler<>(rows), initial, stock,
                     Map.of(), Set.of(), Set.of(), true, b)) {
            trial.publishTo(p -> {
                var c = p.seedOptimality();
                if (c != null && (c.lowerTypeBound() > 0 || !p.seeds().isEmpty() &&
                        (c.cardinalityProven() || c.quantitiesParetoProven()))) throw new AssertionError(c);
            });
            while (!trial.step()) {}
            var plan = trial.result();
            PlanVerifier.verify(plan.fundedForVerification());
            PlanVerifier.verifyRuntimeInventory(plan.fundedForVerification());
            var c = plan.seedOptimality();
            if (!plan.seeds().isEmpty() || !plan.missing().equals(bill) || c == null ||
                    !c.cardinalityProven() || !c.quantitiesParetoProven() ||
                    !plan.patternTimesExact().equals(Map.of("source", BigInteger.valueOf(n), "read", BigInteger.valueOf(n))))
                throw new AssertionError("Hidden read " + plan.seeds() + " " + c);
        } finally {
            if (b.reservedBytes() != 0) throw new AssertionError("Trial leak");
        }
    }

    private static void rejected(boolean supplied, boolean cancel) {
        var b = new PlanningBudget(0, 2_000_000, () -> false);
        var word = original(1);
        var macro = new BackwardCoverability.Action<>(word,
                SequenceSummary.of(word, Map.of("old", OLD, "source", SOURCE)));
        var start = Map.of("A", BigInteger.ONE, "B", BigInteger.ONE, "S", supplied ? BigInteger.ONE : BigInteger.ZERO);
        try (var search = new BackwardCoverability<>(List.of(OLD, tool(true), SOURCE), start,
                     Map.of("T", BigInteger.ONE), Set.of(), List.of(macro), b, 32768)) {
            search.retainFrontier();
            while (!search.step()) {}
            if (!search.resumeAfterRejection()) throw new AssertionError("Missing macro");
            if (cancel) b.cancel();
            var expected = new PlanStep.Sequence(List.of(new PlanStep.Batch("source", 1), new PlanStep.Batch("read", 1)));
            try {
                do {
                    while (!search.step()) {}
                    if (cancel) throw new AssertionError("Ignored cancellation");
                    if (expected.equals(search.witness()) && supplied) return;
                } while (search.resumeAfterRejection());
                if (supplied || search.result() != BackwardCoverability.Result.UNKNOWN)
                    throw new AssertionError("Bad result after rejection " + search.result());
            } catch (CancellationException e) {
                if (!cancel) throw e;
            }
        } finally {
            if (b.reservedBytes() != 0) throw new AssertionError("Retained frontier leak");
        }
    }

    public static void main(String[] args) {
        for (boolean a : List.of(false, true)) for (boolean b : List.of(false, true)) {
            rejected(a, b);
            challenge(a, b, false);
            challenge(a, b, true);
        }
    }
}
