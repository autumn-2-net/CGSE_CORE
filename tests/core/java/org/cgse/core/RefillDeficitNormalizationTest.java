// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** Force-production stock loans remain usable when importing canonical refill alternatives. */
public final class RefillDeficitNormalizationTest {
    private static void check(boolean okay, String why) { if (!okay) throw new AssertionError(why); }
    private static void bill(GraphPlan<String> plan, Map<String, Long> stock) {
        var expected = new LinkedHashMap<String, BigInteger>();
        plan.initialExact().forEach((key, amount) -> {
            BigInteger available = BigInteger.valueOf(stock.getOrDefault(key, 0L));
            BigInteger gap = amount.subtract(available);
            if (gap.signum() > 0) expected.put(key, gap);
        });
        check(expected.equals(plan.missingExact()), "Incorrect shortage: " + plan.missingExact() + " expected " + expected);
        PlanVerifier.initialExact(plan.steps(), plan.recipes(), plan.target(), plan.amount(), plan.seeds())
                .forEach((key, need) -> check(plan.initialExact().getOrDefault(key, BigInteger.ZERO).compareTo(need) >= 0,
                        "Unfunded physical prefix/final reserve: " + key));
        check(SequenceSummary.of(plan.steps(), plan.recipes()).delta(plan.target()).compareTo(BigInteger.valueOf(plan.amount())) >= 0,
                "Target stock loan replaced manufacturing");
        for (var alternative : plan.alternatives()) bill(alternative, stock);
    }
    public static void main(String[] args) {
        // Trial 296, seed 2992026. k0 can be borrowed for r0 but not credited as production.
        var recipes = List.of(
                row("r0", Map.of("k0", 3L, "k5", 1L), Map.of("k5", 2L, "k0", 3L)),
                row("r1", Map.of("k4", 2L, "k5", 1L), Map.of("k0", 1L, "k4", 2L)),
                row("r2", Map.of("k2", 2L, "k5", 3L), Map.of("k2", 1L, "k3", 3L)),
                row("r3", Map.of("k2", 1L), Map.of("k3", 5L)),
                row("r4", Map.of("k0", 6L), Map.of("k4", 4L)),
                row("r5", Map.of("k5", 2L, "k0", 3L), Map.of("k2", 5L)),
                row("r6", Map.of("k0", 1L, "k4", 1L), Map.of("k1", 1L)),
                row("r7", Map.of("k0", 1L), Map.of("k4", 2L)));
        var stock = Map.of("k0", 1L, "k1", 6L, "k2", 3L, "k3", 3L, "k4", 3L, "k5", 0L);
        run(recipes, stock, 2, true);
        run(recipes, stock, 2, false);
        System.out.println("RefillDeficitNormalizationTest PASS");
    }

    private static GraphRecipe<String> row(String id, Map<String, Long> in, Map<String, Long> out) {
        return new GraphRecipe<>(id, id, in.entrySet().stream().sorted(Map.Entry.comparingByKey())
                .map(e -> new GraphRecipe.Slot<>(e.getKey(), e.getValue())).toList(), out);
    }

    private static void run(List<GraphRecipe<String>> recipes, Map<String, Long> stock, int amount, boolean automatic) {
        var budget = new PlanningBudget(0, 131072, 16L << 20, () -> false, System::nanoTime);
        GraphPlan<String> plan;
        // Preserve the original three-unit direct bill oracle with a fixed
        // one-unit reserve. Automatic preservation has a stronger obligation.
        var work = new GraphPlanningWork<>(new GraphCompiler<>(recipes), "k0", amount, stock,
                Set.of(), automatic ? Map.of() : Map.of("k5", 1L), automatic, true, budget);
        try {
            while (!work.step()) {}
            plan = work.result(); bill(plan, stock);
            // These bills are incomparable. The target loan spends less
            // of the k5 reserve and can itself be primary. Both witnesses
            // must survive, including their independent production proofs.
            var choices = new ArrayList<>(plan.alternatives());
            choices.add(plan.withAlternatives(List.of()));
            var loan = choices.stream().filter(p -> p.patternTimesExact().containsKey("r0") &&
                    p.missingExact().equals(Map.of("k0", BigInteger.TWO, "k5", BigInteger.ONE)))
                    .findFirst().orElseThrow();
            GraphPlan<String> direct;
            if (automatic) {
                // Only r0 increases k0+k5. After delivery, r1 can convert k5
                // to k0, but r0 still needs three k0 plus one k5 to restart.
                for (var p : choices) {
                    var summary = SequenceSummary.of(p.steps(), p.recipes());
                    var target = BigInteger.valueOf(stock.get("k0") - amount)
                            .add(p.missingExact().getOrDefault("k0", BigInteger.ZERO)).add(summary.delta("k0"));
                    var seed = p.missingExact().getOrDefault("k5", BigInteger.ZERO).add(summary.delta("k5"));
                    check(seed.signum() > 0 && target.add(seed).compareTo(BigInteger.valueOf(4)) >= 0,
                            "Cannot restart after delivery: " + p.missingExact());
                }
                direct = choices.stream().filter(p -> p.missingExact().equals(Map.of("k5", BigInteger.valueOf(3))))
                        .findFirst().orElseThrow();
            } else {
                direct = choices.stream().filter(p -> p.patternTimesExact().equals(Map.of("r1", BigInteger.TWO)) &&
                        p.missingExact().equals(Map.of("k5", BigInteger.valueOf(3)))).findFirst().orElseThrow();
            }
            check(direct.netProductionVerified(), "Direct production certificate was lost");
            check(loan.missingExact().equals(Map.of("k0", BigInteger.TWO, "k5", BigInteger.ONE)),
                    "Valid target-stock loan was lost");
            check(loan.netProductionVerified(), "Deficit annotation lost production certificate");
            var labelled = loan.withMissingSources(GraphPlan.MissingSource.CYCLE_BOUNDARY, Map.of())
                    .withRefillCycles(List.of(List.of(recipes.get(0))));
            var frontier = labelled.withAlternatives(List.of(direct, labelled.withAlternatives(List.of())));
            var compiler = new GraphCompiler<>(recipes);
            for (long onHand : new long[]{1, 2}) {
                var available = new HashMap<>(stock);
                available.put("k0", onHand);
                var b = new PlanningBudget(0, 10_000, 1L << 20, () -> false, System::nanoTime);
                try (var ledger = NormalizedArchiveTest.open(compiler, frontier, available, Set.of(), b)) {
                    while (ledger.busy()) ledger.step();
                    var result = ledger.result();
                    bill(result, available);
                    var options = new ArrayList<>(result.alternatives());
                    options.add(result);
                    check(options.size() == 2, "Duplicate lost a distinct bill or was admitted twice");
                    var rebound = options.stream().filter(p -> p.steps() == loan.steps()).findFirst().orElseThrow();
                    check(rebound.netProductionVerified() && rebound.initialExact() == loan.initialExact(),
                            "Repricing replaced physical witness");
                    check(rebound.missing().equals(Map.of("k0", 3 - onHand, "k5", 1L)), "Incorrect loan");
                    check(rebound.refillCycles().isEmpty() && rebound.refillOptimality() == null,
                            "Old domain annotation reused");
                    check(options.stream().anyMatch(p -> p.steps() == direct.steps()), "Alternative lost");
                }
                check(b.reservedBytes() == 0 && b.nodes() > 0, "Import work or lifetime");
            }
            check(frontier.refillCycles().equals(labelled.refillCycles()) &&
                    frontier.missingBoundary("k0").source() == GraphPlan.MissingSource.CYCLE_BOUNDARY,
                    "Source plan was mutated");
        } finally { work.close(); }
        check(budget.reservedBytes() == 0, "Canonical import leaked memory");
    }
}
