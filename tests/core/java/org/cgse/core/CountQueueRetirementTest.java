// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static java.math.BigInteger.*;

/** A retired integer request can share a still-running planning budget. */
public final class CountQueueRetirementTest {
    private static final List<ExactLinearProgram.Constraint> REQUIRED = List.of(
            new ExactLinearProgram.Constraint(Map.of(0, ONE.negate(), 1, ONE.negate()), TWO.negate()));
    private static final List<GraphRecipe<String>> CYCLE = List.of(
            new GraphRecipe<>("a", "a", List.of(new GraphRecipe.Slot<>("x", 1)), Map.of("y", 1L)),
            new GraphRecipe<>("z", "z", List.of(new GraphRecipe.Slot<>("y", 1)), Map.of("x", 1L, "p", 1L)));

    public static void main(String[] args) {
        branch(false);
        branch(true);
        repair(false);
        repair(true);
        quick();
        views();
        prices();
    }

    private static PlanningBudget budget() {
        var b = new PlanningBudget(0, 100_000, 16L << 20, () -> false, System::nanoTime);
        b.enableAlgorithmMetrics();
        return b;
    }

    private static void retired(PlanningBudget b) {
        if (b.reservedBytes() != 0) throw new AssertionError("Retained workspace");
        var before = b.algorithmMetrics().instances();
        if (before.isEmpty()) throw new AssertionError("No active service observed");
        b.charge(1); // Simulate other work without sealing this budget.
        var after = b.algorithmMetrics().instances();
        for (int i = 0; i < before.size(); i++) if (!before.get(i).equals(after.get(i)))
            throw new AssertionError("Wait still accruing after owner close " + after.get(i));
    }

    private static void branch(boolean run) {
        var b = budget().disableAlgorithms(Set.of(CountAlgorithm.LP.id));
        try (var s = new IntegerCountSearch<>(new GraphCompiler<>(CYCLE), "p", 1, Map.of("x", 1L),
                Map.of(), Set.of(), Set.of(), false, true, b, 0);
             var branch = s.proposal(new BigInteger[]{ONE, ONE}, new PlanStep.Sequence(List.of(
                     new PlanStep.Batch("a", 1), new PlanStep.Batch("z", 1))))) {
            int existing = b.algorithmMetrics().instances().size();
            var peers = new CountBranchPortfolio(branch);
            try {
                peers.originalBoolean(new CountBoolean(REQUIRED, new BigInteger[]{ZERO, ZERO},
                        new BigInteger[]{ONE, ONE}, b));
                var stats = b.algorithmMetrics();
                if (stats.instances().size() != existing + 1 || stats.algorithms().containsKey(CountAlgorithm.LP.id))
                    throw new AssertionError("An unopened cursor registered a queue instance");
                if (run) {
                    while (peers.active()) {
                        var ticket = peers.select(false);
                        try (var turn = ticket.begin()) {
                            b.charge(1);
                            if (ticket.key() == CountAlgorithm.BOOLEAN) peers.step(CountAlgorithm.BOOLEAN, turn);
                        }
                    }
                    var receipt = b.algorithmMetrics().algorithms().get(CountAlgorithm.BOOLEAN.id);
                    if (receipt.dispatches() == 0 || !receipt.equals(b.algorithmMetrics().algorithms().get(CountAlgorithm.BOOLEAN.id)))
                        throw new AssertionError("A completed cursor still waits for the next branch");
                }
            } finally {
                peers.retire(null);
            }
        }
        retired(b);
    }

    private static void repair(boolean run) {
        var b = budget();
        var half = new ExactRational(ONE, TWO);
        try (var repair = new CountRepairPortfolio(REQUIRED, new BigInteger[]{ZERO, ZERO},
                new BigInteger[]{ONE, ONE}, new ExactRational[]{half, half}, null, b)) {
            if (run) {
                CountFrontierChecks.finish(b, 1, repair::step);
                if (!java.util.Arrays.equals(repair.counts(), new BigInteger[]{ONE, ONE}))
                    throw new AssertionError("Lost first solution");
            }
        }
        retired(b);
    }

    // Nine turns need nine fuel and at least nine a. The blue route
    // attains both bounds with exactly the available b. The pricing job
    // can finish while a separate attempt at the purchase corner is live.
    private static void prices() {
        var first = new GraphRecipe.Slot<>("m0", 1);
        var fuel = new GraphRecipe.Slot<>("fuel", 1);
        var recipes = List.of(
                new GraphRecipe<>("red", "red", List.of(first, fuel, new GraphRecipe.Slot<>("b", 1),
                        new GraphRecipe.Slot<>("a", 2)), Map.of("m1", 1L)),
                new GraphRecipe<>("blue", "blue", List.of(first, fuel, new GraphRecipe.Slot<>("b", 2),
                        new GraphRecipe.Slot<>("a", 1)), Map.of("m1", 1L)),
                new GraphRecipe<>("arc", "arc", List.of(new GraphRecipe.Slot<>("m1", 1)), Map.of("m2", 1L)),
                new GraphRecipe<>("end", "end", List.of(new GraphRecipe.Slot<>("m2", 1)), Map.of("m0", 1L, "G", 1L)));
        var b = budget();
        var stock = Map.of("m0", 1L, "fuel", 0L, "b", 18L, "a", 8L);
        try (var search = new CountSupplySearch<>(new GraphCompiler<>(recipes), "G", 9, stock, Set.of(), true, b, 0)) {
            while (!search.step()) {}
            var plan = search.result();
            if (plan == null || !plan.missingExact().equals(Map.of("a", ONE, "fuel", valueOf(9))))
                throw new AssertionError("Wrong cycle bill");
            PlanVerifier.verify(plan.fundedForVerification());
        }
        if (b.algorithmMetrics().algorithms().get("count_supply_pricing").waitingNanos() != 0)
            throw new AssertionError("Completed pricing was parked during corner search");
        retired(b);
    }

    private static void views() {
        var b = budget().disableAlgorithms(Set.of("count_view_discovery"));
        try (var models = CountModelViews.create(REQUIRED, new BigInteger[]{ZERO, ZERO},
                new BigInteger[]{ONE, ONE}, b); var search = new CountViewSearch(models, b)) {
            search.mode(CountPortfolioPolicy.Mode.PROOF);
            search.resume();
            search.mode(CountPortfolioPolicy.Mode.FIRST_WITNESS);
            CountFrontierChecks.finish(search, b, 1);
            if (b.algorithmMetrics().algorithms().containsKey("count_view_discovery") ||
                    !java.util.Arrays.equals(search.counts(), new BigInteger[]{ONE, ONE}))
                throw new AssertionError("Disabled discovery affected the existing views");
        }
        retired(b);
    }

    private static void quick() {
        var b = budget();
        try (var quick = new CountQuickSolve(REQUIRED, new BigInteger[]{ZERO, ZERO},
                new BigInteger[]{ONE, ONE}, b, false)) {
            CountFrontierChecks.visit(b, 1, quick::step);
            CountFrontierChecks.finish(b, 1, quick::step);
            if (!java.util.Arrays.equals(quick.counts(), new BigInteger[]{ONE, ONE}))
                throw new AssertionError("Failed to resume quick solve");
        }
        retired(b);
    }
}
