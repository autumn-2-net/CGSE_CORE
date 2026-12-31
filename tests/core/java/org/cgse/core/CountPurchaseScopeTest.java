// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;

/** The bounded order owns one closure. Its choices, purchases and proofs
 * cannot escape to the next credit box, even across a warm catalog. */
public final class CountPurchaseScopeTest {
    private static final Map<String, Long> STOCK = Map.of("ore", 3L, "fuel", 4L);
    private static final List<GraphRecipe<String>> RECIPES = List.of(
            recipe("ore", "left"), recipe("fuel", "right"),
            new GraphRecipe<>("assemble", "", List.of(new GraphRecipe.Slot<>("left", 1L),
                    new GraphRecipe.Slot<>("right", 1L)), Map.of("target", 1L)));

    private static GraphRecipe<String> recipe(String key, String part) {
        return new GraphRecipe<>(part, "", List.of(new GraphRecipe.Slot<>(key, 1L)), Map.of(part, 1L));
    }

    public static void main(String[] args) {
        var compiler = new GraphCompiler<>(RECIPES);
        // Four firings of each recipe are required. A fourth ore funds
        // the word. A fifth fuel cannot substitute for that ore.
        run(compiler, "ore", 16 << 20, false);
        var cost = compiler.cacheMetrics().caches().get("count_catalog");
        if (cost.hits() + cost.misses() > 1) throw new AssertionError("Repeated purchase closure " + cost);
        run(compiler, "fuel", 16 << 20, false);
        run(compiler, "ore", 16 << 20, true);
        run(compiler, "ore", 16 << 20, false);
        run(new GraphCompiler<>(RECIPES), "ore", 160 << 10, false);
        // The integer lane also has a physical word at this cap. Its
        // forward frontier must yield the space needed to replay it.
        for (int kib : new int[]{160, 164, 168})
            run(new GraphCompiler<>(RECIPES), "ore", kib << 10, false,
                    "count_proposal_demand", "count_proposal_cycle");
        for (var stop : Stop.values()) blockedTraversal(stop);
    }

    private enum Stop { IDLE, CANCEL, LIMIT }

    /** The funded original order is feasible. An unfinished marking
     * therefore cannot be used to close the original proof domain. */
    private static void blockedTraversal(Stop stop) {
        var budget = new PlanningBudget(0, 50_000, 32L << 10, () -> false, System::nanoTime);
        var journal = new CountProof.Journal(1L << 20);
        budget.proofJournal(journal);
        budget.enableAlgorithmMetrics();
        long held = 0;
        try (var job = new IntegerCountSearch<>(new GraphCompiler<>(RECIPES), "target", 4,
                Map.of("ore", 4L, "fuel", 4L), Map.of(), Set.of(), Set.of(), false, true, budget, 0)) {
            boolean stopSent = false;
            try {
                for (int visits = 0; !job.step(); visits++) {
                    if (visits >= 50_000) throw new AssertionError("Waited without a producer");
                    var lane = budget.algorithmMetrics().algorithms().get("count_reachability");
                    if (lane == null) continue;
                    if (held == 0) {
                        held = budget.availableBytes();
                        budget.reserve(held);
                    }
                    if (lane.dispatches() > 0 && !stopSent) {
                        stopSent = true;
                        if (stop == Stop.CANCEL) budget.cancel();
                        if (stop == Stop.LIMIT) budget.charge(budget.remainingWork());
                    }
                }
                if (stop != Stop.IDLE) throw new AssertionError("Suppressed " + stop);
            } catch (CancellationException expected) {
                if (stop != Stop.CANCEL) throw expected;
            } catch (PlanningBudget.Exhausted expected) {
                if (stop != Stop.LIMIT || expected.limit() != PlanningBudget.Limit.SEARCH_LIMIT) throw expected;
            }
            if (!stopSent || job.infeasible() || job.result() != null || !journal.executions().isEmpty())
                throw new AssertionError("Missing suspension or false conclusion");
        } finally {
            if (held != 0) budget.release(held);
            if (budget.reservedBytes() != 0) throw new AssertionError("Leaked blocked traversal");
        }
    }

    private static void run(GraphCompiler<String> compiler, String key, int cap, boolean cancel, String... disabled) {
        var budget = new PlanningBudget(0, 50_000, cap, () -> false, System::nanoTime).disableAlgorithms(Set.of(disabled));
        var journal = new CountProof.Journal(1L << 20);
        budget.proofJournal(journal);
        var credit = Map.of(key, BigInteger.ONE);
        try (var job = new CountFunding<>(compiler, "target", 4, STOCK, Map.of(), Set.of(), Set.of(),
                false, true, credit, budget, System.nanoTime())) {
            while (!job.step()) {
                if (budget.proofJournal() != journal) throw new AssertionError("Scope leaked across pause");
                if (cancel && budget.searchWork() > 0) {
                    budget.cancel();
                    try { job.step(); throw new AssertionError("Cancellation ignored"); }
                    catch (CancellationException expected) { return; }
                }
            }
            if (cancel) throw new AssertionError("Never exercised cancellation");
            if (budget.candidates().firstVerifiedSearchWork() >= 0 || !journal.entries().isEmpty() ||
                    !journal.executions().isEmpty() || journal.root() != null)
                throw new AssertionError("Projected result leaked into original order");
            var plan = job.result();
            if (!"ore".equals(key)) {
                if (plan != null) throw new AssertionError("Credit inherited from previous order");
                return;
            }
            if (plan == null || !job.atCap() || !plan.missingExact().equals(credit))
                throw new AssertionError("Lost exact paid witness");
            PlanVerifier.verify(plan.fundedForVerification());
            var byId = new HashMap<String, GraphRecipe<String>>();
            RECIPES.forEach(r -> byId.put(r.id(), r));
            var replay = HistoricalFixtures.summary(plan.steps(), byId);
            replay.need().forEach((k, amount) -> {
                if (amount.compareTo(BigInteger.valueOf(STOCK.getOrDefault(k, 0L))
                        .add(credit.getOrDefault(k, BigInteger.ZERO))) > 0)
                    throw new AssertionError("Unpaid prefix " + k);
            });
            if (!BigInteger.valueOf(4).equals(replay.delta().get("target")))
                throw new AssertionError("Incorrect delivery");
        } finally {
            if (budget.reservedBytes() != 0 || budget.peakBytes() > cap)
                throw new AssertionError("Purchase box leaked memory or exceeded its limit");
        }
    }
}
