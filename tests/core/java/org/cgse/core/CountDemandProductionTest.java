// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** A returned target can fund other materials without being a useful source of fresh output. */
public final class CountDemandProductionTest {
    private static GraphRecipe<String> r(String id, String input, long n, long returned, boolean feed) {
        var slots = new ArrayList<GraphRecipe.Slot<String>>();
        slots.add(new GraphRecipe.Slot<>(input, n));
        if (feed) slots.add(new GraphRecipe.Slot<>("ore", 1));
        return new GraphRecipe<>(id, id, slots, Map.of("T", returned));
    }

    private static void check(boolean ok, String detail) {
        if (!ok) throw new AssertionError(detail);
    }

    private static GraphPlan<String> solve(List<GraphRecipe<String>> recipes, long amount,
                                           Map<String, Long> stock, boolean preserve, boolean force) {
        var b = new PlanningBudget(0, 131072, 16L << 20, () -> false, System::nanoTime);
        GraphPlan<String> plan;
        try (var search = new CountDemandSearch<>(new GraphCompiler<>(recipes), "T", amount, stock, Set.of(),
                Map.of(), Set.of(), preserve, force, b, System.nanoTime())) {
            while (!search.step()) {}
            plan = search.result();
        } finally { check(b.reservedBytes() == 0, "count proposal leaked"); }
        check(plan != null && plan.status().executable() && plan.missingExact().isEmpty(), "funded proposal lost");
        check(plan.amount() == amount && plan.target().equals("T"), "changed order");
        plan.initialExact().forEach((key, n) -> check(
                n.compareTo(BigInteger.valueOf(stock.getOrDefault(key, 0L))) <= 0, "overdrawn " + key));
        PlanVerifier.verify(plan);
        PlanVerifier.verifyRuntimeInventory(plan);
        if (force) try (var replay = new PlanVerification<>(plan, b)) {
            while (!replay.step()) {}
            try (var proof = new ForceCraftProof<>(plan, replay, Map.of(), b)) {
                while (!proof.step()) {}
                check(proof.proved(), "unproved production");
            }
        }
        check(b.reservedBytes() == 0, "production replay leaked");
        return plan;
    }

    public static void main(String[] args) {
        var make = r("make", "ore", 1, 3, false);
        var drain = r("drain", "T", 3, 1, false);
        var passive = new GraphRecipe<>("passive", "passive", List.of(new GraphRecipe.Slot<>("T", 1)),
                Map.of("T", 1L, "Y", 1L));
        var stock = Map.of("T", 4L, "ore", 3L);
        for (var other : List.of(drain, passive)) for (var order : List.of(List.of(make, other), List.of(other, make))) {
            for (boolean preserve : List.of(false, true)) {
                var plan = solve(order, 3, stock, preserve, true);
                check(plan.patternTimes().equals(Map.of("make", 1L)), "processed a passive return " + plan.patternTimes());
                var plain = solve(order, 3, stock, preserve, false);
                check(plain.patternTimes().isEmpty() && plain.initial().equals(Map.of("T", 3L)), "stock ignored");
            }
        }

        // The preferred end of the first sweep lacks feed. The reverse
        // sweep still has the productive middle column.
        var blocked = r("blocked", "absent", 1, 3, false);
        var retry = solve(List.of(drain, make, blocked), 3, stock, false, true);
        check(retry.patternTimes().equals(Map.of("make", 1L)), "lost alternate source");

        // A productive same-key batch may spend a real target seed.
        var grow = r("grow", "T", 1, 2, true);
        var growth = solve(List.of(grow, drain), 2, Map.of("T", 1L, "ore", 1L), false, true);
        check(growth.patternTimes().equals(Map.of("grow", 1L)), "indivisible growth rejected");

        var finish = r("finish", "K", 1, 3, false);
        for (boolean preserve : List.of(false, true)) {
            // Spending one net T is essential in the first case. The
            // second needs an unchanged T back after delivery.
            long start = preserve ? 1 : 2;
            var open = new GraphRecipe<>("open", "open", List.of(
                    new GraphRecipe.Slot<>("T", start), new GraphRecipe.Slot<>("ore", 1)),
                    Map.of("T", 1L, "K", 1L));
            for (var order : List.of(List.of(open, finish), List.of(finish, open))) {
                var p = solve(order, 3, Map.of("T", start, "ore", 1L), preserve, true);
                check(p.patternTimes().equals(Map.of("open", 1L, "finish", 1L)), "startup coproduct lost");
                check(p.seeds().equals(preserve ? Map.of("T", 1L) : Map.of()), "wrong startup restoration");
                check(SequenceSummary.of(p.steps(), p.recipes()).delta("T").longValueExact() == 4 - start,
                        "wrong physical gain");
            }
        }
    }
}
