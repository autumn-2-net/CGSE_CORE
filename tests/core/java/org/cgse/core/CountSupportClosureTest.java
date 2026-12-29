// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import static java.math.BigInteger.*;

/** Only complete original-arc replay may produce a usable exit cut. */
public final class CountSupportClosureTest {
    private static GraphRecipe<String> recipe(String id, String key, Map<String, Long> outputs) {
        return new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>(key, 1)), outputs);
    }

    public static void main(String[] args) {
        cancellation();
        for (int population : new int[]{0, 24, 1100}) {
            for (boolean open : List.of(false, true)) {
                long paid = run(population, open, 1_000_000, false, false);
                if (run(population, open, paid, false, false) != paid)
                    throw new AssertionError("Last paid arc was skipped");
                run(population, open, paid - 1, true, false);
                if (population > 0) run(population, open, paid, false, true);
            }
        }
    }

    private static void cancellation() {
        var cancelled = new java.util.concurrent.atomic.AtomicBoolean();
        var b = new PlanningBudget(0, 1_000_000, 1_000_000, 0, 64L << 20, cancelled::get, System::nanoTime);
        b.proofJournal(new CountProof.Journal(4L << 20));
        var recipe = recipe("expand", "A", Map.of("A", 2L, "T", 1L));
        try (var model = RecipeCountModel.create(new GraphCompiler<>(List.of(recipe)), "T", 2000,
                Map.of("A", 1L), Map.of(), Set.of(), Set.of(), true, b);
             var arm = CountSupportSearch.allSources(model, b)) {
            checkUnpublished(arm, b);
            if (arm.step()) throw new AssertionError("No partial search to interrupt");
            cancelled.set(true);
            try {
                while (!arm.step()) {}
                throw new AssertionError("Ignored cancellation");
            } catch (java.util.concurrent.CancellationException expected) {
                checkUnpublished(arm, b);
            }
        } finally {
            if (b.reservedBytes() != 0) throw new AssertionError("Cancellation leak");
        }
    }

    private static void checkUnpublished(CountSupportSearch<?> arm, PlanningBudget b) {
        if (arm.cut() != null || arm.counts() != null || arm.witness() != null ||
                !b.proofJournal().executions().isEmpty())
            throw new AssertionError("Partial support result published");
    }

    private static long run(int population, boolean open, long limit, boolean partial, boolean pressure) {
        var rules = new ArrayList<GraphRecipe<String>>();
        rules.add(recipe("start", "A", Map.of("B", 1L)));
        if (population == 0)
            rules.add(recipe("finish", "B", Map.of("A", 1L, "T", 1L)));
        else {
            rules.add(recipe("back", "B", Map.of("A", 1L)));
            rules.add(new GraphRecipe<>("finish", "finish", List.of(new GraphRecipe.Slot<>("B", 1),
                    new GraphRecipe.Slot<>("C", 1)), Map.of("T", 1L)));
        }
        if (open) rules.add(recipe("seed", "ore", Map.of(population == 0 ? "A" : "C", 1L)));
        var b = new PlanningBudget(0, limit, 1_000_000, 0, 64L << 20, () -> false, System::nanoTime);
        var journal = new CountProof.Journal(4L << 20);
        b.proofJournal(journal);
        var stock = Map.of("A", (long) population, "ore", 1L);
        try (var model = RecipeCountModel.create(new GraphCompiler<>(rules), "T", 1, stock, Map.of(),
                Set.of(), Set.of(), false, b)) {
            var selected = model.recipes.stream().map(r -> r.id().equals("seed") ? ZERO : ONE)
                    .toArray(BigInteger[]::new);
            try (var arm = open ? new CountSupportSearch<>(model, selected, b) : CountSupportSearch.allSources(model, b)) {
                long held = pressure ? b.availableBytes() : 0;
                if (pressure) b.reserve(held);
                boolean stopped = false;
                try {
                    CountFrontierChecks.finish(b, 37, arm::step);
                } catch (PlanningBudget.Exhausted exhausted) {
                    if (!partial || exhausted.limit() != PlanningBudget.Limit.SEARCH_LIMIT) throw exhausted;
                    stopped = true;
                } finally {
                    if (pressure) b.release(held);
                }
                if (partial || pressure) {
                    if (partial != stopped || pressure && arm.result() != CountSupportSearch.Result.UNKNOWN ||
                            arm.cut() != null || arm.counts() != null || !journal.executions().isEmpty())
                        throw new AssertionError("Incomplete certificate became a conclusion");
                } else {
                    var entries = journal.executions();
                    if (arm.result() != CountSupportSearch.Result.CLOSED || entries.size() != 1 ||
                            ExecutionProof.verify(entries.get(0), 1_000_000) != CountProof.Verdict.VERIFIED)
                        throw new AssertionError("Completed replay lost");
                    int seed = Arrays.asList(selected).indexOf(ZERO);
                    var outside = open ? Map.of(seed, ONE.negate()) : Map.<Integer, BigInteger>of();
                    if (!arm.cut().terms().equals(outside) || !arm.cut().upper().equals(ONE.negate()) ||
                            entries.get(0).states().size() != population + 1)
                        throw new AssertionError("Invalid closure or boundary");
                }
                return b.searchWork();
            }
        } finally {
            if (b.reservedBytes() != 0) throw new AssertionError("Support leak");
        }
    }
}
