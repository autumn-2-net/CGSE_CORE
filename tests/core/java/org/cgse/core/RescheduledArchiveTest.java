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

    private static PlanningBudget budget(long limit) {
        return new PlanningBudget(0, limit, 8L << 20, () -> false, System::nanoTime);
    }

    private static void verify(GraphPlan<String> p, List<GraphRecipe<String>> catalog) {
        if (p.status().executable() || !SEEDS.equals(p.seeds())) throw new AssertionError("Scope drift");
        PlanVerifier.verify(p.fundedForVerification());
        var b = budget(100_000);
        var replay = new RefillWitnessCheck<>(new GraphCompiler<>(catalog), STOCK, Set.of(), SEEDS, Set.of(), true, b);
        try {
            while (!replay.step(p)) {}
            if (!replay.accepted() || !replay.netProduction(p)) throw new AssertionError("Invalid " + p.missing());
        } finally { replay.reset(); }
        if (b.reservedBytes() != 0) throw new AssertionError("Replay leaked");
    }

    private static long run(boolean solo, boolean two, long work, boolean complete) {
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
                two ? Map.of("B", 2L, "D", 1L) : Map.of("B", 2L), PlanningStatus.refill(false), 0, 0);
        var other = new GraphPlan<>("G", 1, true, new PlanStep.Batch("other", 1), Map.of("other", OTHER),
                Map.of("Y", 1L), SEEDS, Map.of("Y", 1L), PlanningStatus.refill(false).in(PlanningStatus.Model.INCOMPLETE), 0, 0);
        verify(first, catalog);
        verify(other, catalog);
        var b = budget(work);
        var before = solo ? first : first.withAlternatives(List.of(other));
        // Check the exact handoff in isolation. Rediscovery of the Y recipe
        // elsewhere is a separate receipt and can prove stronger facts.
        var replacement = new PlanStep.Sequence(List.of(new PlanStep.Repeat(new PlanStep.Sequence(List.of(
                new PlanStep.Batch("return", 1), new PlanStep.Batch("make", 1))), 9),
                new PlanStep.Batch("return", 1), new PlanStep.Batch("finish", 1)));
        Map<String, Long> improved = two ? Map.of("B", 1L, "D", 1L) : Map.of("B", 1L);
        var after = new GraphPlan<>("G", 1, true, replacement, bindings,
                PlanVerifier.initialExact(replacement, bindings, "G", 1, SEEDS), SEEDS, improved,
                PlanningStatus.refill(false), 0, 0);
        verify(after, catalog);
        var compiler = new GraphCompiler<>(catalog);
        if (complete && !solo) {
            var whole = budget(100_000);
            try (var workbench = RefillReschedulingTest.reopen(compiler, before, STOCK, Set.of(), whole)) {
                while (!workbench.step()) {}
                GraphPlan<String> answer = workbench.result();
                boolean found = answer.missing().equals(improved);
                verify(answer, catalog);
                for (var item : answer.alternatives()) {
                    verify(item, catalog);
                    found |= item.missing().equals(improved);
                }
                if (!found) throw new AssertionError("A competing endpoint suppressed the physical reordering");
            }
            if (whole.reservedBytes() != 0) throw new AssertionError("Reordering leaked");
        }
        long firstIssued = 0;
        try (var book = new PaymentBook<>(compiler, before, STOCK, Set.of(), SEEDS, Set.of(),
                true, key -> !compiler.producers(key).isEmpty(), b)) {
            book.restore();
            try {
                book.offer(after, false);
                while (book.busy()) {
                    book.step();
                    if (book.result().missing().equals(improved) && firstIssued == 0) firstIssued = b.searchWork();
                }
            } catch (PlanningBudget.Exhausted exhausted) {
                if (exhausted.limit() != PlanningStatus.Stop.SEARCH_LIMIT) throw exhausted;
            }
            var issued = book.result();
            if (issued.missing().equals(improved) != complete || !complete && issued != before)
                throw new AssertionError("Lost or prematurely promoted: " + issued.missing());
            verify(issued, catalog);
            boolean kept = solo;
            for (var p : issued.alternatives()) {
                verify(p, catalog);
                if (p.missing().equals(other.missing()) && p.status().equals(other.status())) kept = true;
            }
            if (!kept) throw new AssertionError("Lost or upgraded an independent Y1 preview after B2 -> B1");
            b.cancel();
            if (book.result() != issued) throw new AssertionError("A cancelled comparison discarded a paid invoice");
        }
        if (b.reservedBytes() != 0) throw new AssertionError("Search leaked");
        return firstIssued;
    }

    public static void main(String[] args) {
        for (boolean solo : List.of(false, true)) for (boolean two : List.of(false, true)) {
            long paid = run(solo, two, 100_000, true);
            run(solo, two, paid, true);
            run(solo, two, paid - 1, false);
            System.out.println("solo=" + solo + " two=" + two + " complete=" + paid);
        }
    }
}
