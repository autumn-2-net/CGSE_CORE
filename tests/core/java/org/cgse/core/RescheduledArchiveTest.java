// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;

/** A strict component-wise improvement with two gaps has already been checked before optional union. */
public final class RescheduledArchiveTest {
    private static final Map<String, Long> SEEDS = Map.of("A", 1L), STOCK = Map.of("feed", 9L);
    private static final GraphRecipe<String> MAKE = new GraphRecipe<>("make", "make", List.of(
            new GraphRecipe.Slot<>("A", 1), new GraphRecipe.Slot<>("feed", 1)), Map.of("B", 1L));
    private static final GraphRecipe<String> BACK = recipe("return", "B", 1, Map.of("A", 2L));
    private static final GraphRecipe<String> OTHER = recipe("other", "Y", 1, Map.of("G", 1L, "A", 1L));

    private static GraphRecipe<String> recipe(String id, String key, long n, Map<String, Long> outputs) {
        return new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>(key, n)), outputs);
    }

    private static PlanningBudget budget(boolean next) {
        return new PlanningBudget(0, 100_000, 100_000, 8192, 8L << 20, () -> false, System::nanoTime, next);
    }

    private static void verify(GraphPlan<String> p, List<GraphRecipe<String>> catalog) {
        if (p.feasible() || !SEEDS.equals(p.seeds())) throw new AssertionError("Scope drift");
        PlanVerifier.verify(p.fundedForVerification());
        var b = budget(false);
        var replay = new RefillWitnessCheck<>(new GraphCompiler<>(catalog), STOCK, Set.of(), SEEDS, Set.of(), true, b);
        try {
            while (!replay.step(p)) {}
            if (!replay.accepted() || !replay.netProduction(p)) throw new AssertionError("Invalid " + p.missing());
        } finally { replay.reset(); }
        if (b.reservedBytes() != 0) throw new AssertionError("Replay leaked");
    }

    private static void run(String mode, boolean two) {
        var finish = two ? new GraphRecipe<>("finish", "finish", List.of(
                new GraphRecipe.Slot<>("A", 10), new GraphRecipe.Slot<>("D", 1)), Map.of("G", 1L))
                : recipe("finish", "A", 10, Map.of("G", 1L));
        var catalog = List.of(MAKE, BACK, finish, OTHER);
        var bindings = new LinkedHashMap<String, GraphRecipe<String>>();
        catalog.subList(0, 3).forEach(r -> bindings.put(r.id(), r));
        var ring = new PlanStep.Sequence(List.of(new PlanStep.Repeat(new PlanStep.Sequence(List.of(
                new PlanStep.Batch("return", 1), new PlanStep.Batch("make", 2))), 4),
                new PlanStep.Batch("return", 6), new PlanStep.Batch("finish", 1)));
        var first = new GraphPlan<>("G", 1, true, ring, bindings, two ?
                Map.of("B", 2L, "feed", 8L, "D", 1L) : Map.of("B", 2L, "feed", 8L), SEEDS,
                two ? Map.of("B", 2L, "D", 1L) : Map.of("B", 2L), GraphPlan.Result.MISSING_INPUT, 0, 0);
        var other = new GraphPlan<>("G", 1, true, new PlanStep.Batch("other", 1), Map.of("other", OTHER),
                Map.of("Y", 1L), SEEDS, Map.of("Y", 1L), GraphPlan.Result.INCOMPLETE_MODEL, 0, 0);
        verify(first, catalog);
        verify(other, catalog);
        var b = budget(mode.endsWith("Next"));
        var before = mode.contains("Solo") ? first : first.withAlternatives(List.of(other));
        GraphPlan<String> retained;
        boolean interrupted = false;
        try (var search = new RefillRescheduling<>(before, STOCK, Set.of(), true, false, catalog, Set.of(), b)) {
            while (!search.step()) {
                if (interrupted || !b.diagnostics().contains("verified_finite_bill")) continue;
                if (mode.startsWith("yield")) { interrupted = true; break; }
                if (mode.startsWith("cut")) { interrupted = true; b.charge(b.remainingWork()); }
            }
            retained = search.result();
        }
        if (b.reservedBytes() != 0) throw new AssertionError("Search leaked");
        if (!b.diagnostics().contains("verified_finite_bill")) throw new AssertionError("No replacement attempted");
        verify(retained, catalog);
        if (!retained.missing().equals(two ? Map.of("B", 1L, "D", 1L) : Map.of("B", 1L))) throw new AssertionError("New verified bill lost");
        if (mode.contains("Solo")) return;
        for (var p : retained.alternatives()) {
            verify(p, catalog);
            if (p.missing().equals(other.missing()) && p.result() == other.result()) return;
        }
        throw new AssertionError("Lost or upgraded an independent Y1 preview after B2 -> B1");
    }

    public static void main(String[] args) {
        for (String mode : args.length == 0 ? new String[]{"whole", "wholeNext", "cut", "yield", "cutNext", "yieldNext", "wholeSolo", "cutSolo", "yieldSolo"} : args) {
            run(mode, false);
            run(mode, true);
        }
    }
}
