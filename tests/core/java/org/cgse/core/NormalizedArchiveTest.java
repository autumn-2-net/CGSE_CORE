// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;

/** Stop after a complete, independently paid option and before the next rebased bill. */
public final class NormalizedArchiveTest {
    private static final List<GraphRecipe<String>> RECIPES = List.of("X","Y","Z").stream()
            .map(id -> new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>("T", 1),
                    new GraphRecipe.Slot<>(id, 1)), Map.of("T", 2L))).toList();
    private static final Map<String, Long> CURRENT = Map.of("T", 1L);

    private static void checked(GraphPlan<String> p, Map<String, Long> stock) {
        if (p.status().executable() || p.seedOptimality() != null || !p.alternatives().isEmpty())
            throw new AssertionError("Promoted an unproven option");
        var b = new PlanningBudget(0, 65_536, 8L << 20, () -> false, System::nanoTime);
        var replay = new RefillWitnessCheck<>(new GraphCompiler<>(RECIPES), stock, Set.of(), Map.of(), Set.of(), true, b);
        try {
            while (!replay.step(p)) {}
            if (!replay.accepted() || !replay.netProduction(p)) throw new AssertionError("Unjustified " + p.missing());
            p.markNetProductionVerified();
        } finally { replay.reset(); }
        PlanVerifier.verify(p.fundedForVerification());
        if (b.reservedBytes() != 0) throw new AssertionError("Replay leaked");
    }

    private static GraphPlan<String> option(GraphRecipe<String> r, Map<String, Long> stock) {
        var p = new GraphPlan<>("T", 1, false, new PlanStep.Batch(r.id(), 1), Map.of(r.id(), r),
                r.inputs(), Map.of(), stock.isEmpty() ? r.inputs() : Map.of(r.id(),1L),
                r.id().equals("Y") ? PlanningStatus.unresolved(PlanningStatus.Model.INCOMPLETE) : PlanningStatus.refill(false), 0, 0);
        checked(p, stock);
        return p;
    }

    static PaymentBook<String> open(GraphCompiler<String> compiler, GraphPlan<String> original,
            Map<String, Long> stock, Set<String> excluded, PlanningBudget budget) {
        var book = new PaymentBook<>(compiler, original, stock, Set.of(), Map.of(), excluded, true,
                key -> !compiler.producers(key).isEmpty(), budget);
        book.offer(original, false);
        return book;
    }

    private static Set<String> inspect(GraphPlan<String> result, List<GraphPlan<String>> old) {
        Set<String> choices = new HashSet<>();
        if (result == null) return choices;
        var rows = new ArrayList<>(result.alternatives());
        rows.add(result.withAlternatives(List.of()));
        for (var row : rows) {
            String id = row.recipes().keySet().iterator().next();
            if (!choices.add(id) || !row.netProductionVerified() || !row.status().conditionalPreview()
                    || row.refillOptimality() != null || !row.missing().equals(Map.of(id, 1L))
                    || old.stream().noneMatch(p -> p.steps() == row.steps()))
                throw new AssertionError("Duplicate, stale price, proof or word " + row.missing());
            checked(row, CURRENT);
        }
        return choices;
    }

    public static void main(String[] args) {
        var compiler = new GraphCompiler<>(RECIPES);
        var old = RECIPES.stream().map(r -> option(r, Map.of())
                .withRefillOptimality(new GraphPlan.RefillOptimality(true, true))).toList();
        var original = old.get(0).withAlternatives(old.subList(1, 3));
        boolean before = false, after = false;
        long peak = -1;
        for (long free = 65_536; ; ) {
            var b = new PlanningBudget(0, 65_536, 65_536, () -> false, System::nanoTime);
            long pressure = 65_536 - free;
            b.reserve(pressure);
            try (var book = open(compiler, original, CURRENT, Set.of(), b)) {
                Set<String> published = Set.of();
                try {
                    while (book.busy()) book.step();
                } catch (PlanningBudget.Exhausted ex) {
                    if (ex.limit() != PlanningStatus.Stop.MEMORY_LIMIT || pressure == 0) throw ex;
                    published = inspect(book.result(), old);
                    before |= published.isEmpty();
                    after |= !published.isEmpty();
                    b.release(pressure);
                    pressure = 0;
                    while (book.busy()) book.step();
                }
                var entries = inspect(book.result(), old);
                if (entries.isEmpty() || !entries.containsAll(published)
                        || (entries.size() != old.size() && !book.result().alternativesLimited())
                        || free == 65_536 && entries.size() != old.size())
                    throw new AssertionError("Unreported archive loss " + published + " -> " + entries);
            }
            b.release(pressure);
            if (b.reservedBytes() != 0 || b.peakBytes() > 65_536) throw new AssertionError("Leaked rebase");
            if (peak < 0) { peak = b.peakBytes(); free = 0; }
            else if (++free > peak) break;
        }
        if (!before || !after) throw new AssertionError("Did not induce both early and late memory pressure");
    }
}
