// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;

/** Finite original-stock seed trials with an indirect, partially supplied return. */
public final class SeedBridgeTest {
    private record Oracle(int need, int debit, int refund) {
        // All firing words are finite. Both the producer of V and the old
        // direct batch consume fuel, and the last recipe consumes V.
        boolean grows(int opening, int t, int v, int fuel) {
            int high = debit * need + 1;
            if (t > opening) return true;
            if (v >= need && grows(opening, t + high, v - need, fuel)) return true;
            if (fuel == 0) return false;
            if (t >= high && grows(opening, t + 1, v, fuel - 1)) return true;
            return t >= debit && grows(opening, t + refund - debit, v + 1, fuel - 1);
        }
    }

    private static GraphRecipe<String> row(String id, Map<String, Long> in, Map<String, Long> out) {
        var slots = new ArrayList<GraphRecipe.Slot<String>>();
        in.forEach((k, n) -> slots.add(new GraphRecipe.Slot<>(k, n)));
        return new GraphRecipe<>(id, id, slots, out);
    }

    private static void check(GraphPlan<String> p, int minimum, Map<String, Long> stock) {
        if (!p.feasible()) throw new AssertionError("Lost the original solution");
        PlanVerifier.verify(p);
        PlanVerifier.verifyRuntimeInventory(p);
        p.initial().forEach((key, n) -> {
            if (stock.getOrDefault(key, 0L) < n) throw new AssertionError("Unfunded " + key);
        });
        long loan = p.seeds().getOrDefault("T", 0L);
        if (loan < minimum) throw new AssertionError("Unsupported launch " + p.seeds());
        var claim = p.seedOptimality();
        if (claim == null) return;
        if (claim.lowerTypeBound() > (minimum > 0 ? 1 : 0)
                || claim.quantitiesParetoProven() && loan > minimum)
            throw new AssertionError("False optimum " + claim + " loan=" + loan + " feasible=" + minimum);
    }

    private static void trial(int need, int debit, int refund, int prepaid, int order) {
        long high = debit * need + 1L;
        var old = row("old", Map.of("T", high, "F", 1L), Map.of("T", high + 1));
        var prime = row("prime", Map.of("T", (long) debit, "F", 1L), refund == 0
                ? Map.of("V", 1L) : Map.of("V", 1L, "T", (long) refund));
        var close = row("close", Map.of("V", (long) need), Map.of("T", high));
        var all = List.of(old, prime, close);
        int i = order / 2, j = (i + 1 + (order & 1)) % 3;
        var compiler = new GraphCompiler<>(List.of(all.get(i), all.get(j), all.get(3 - i - j)));
        var stock = prepaid == 0 ? Map.of("T", high, "F", (long) need)
                : Map.of("T", high, "F", (long) need, "V", (long) prepaid);
        var original = new GraphPlan<>("T", 1, true, new PlanStep.Batch("old", 1), Map.of("old", old),
                old.inputs(), Map.of("T", high), Map.of(), GraphPlan.Result.FEASIBLE_NOT_PROVEN_OPTIMAL, 0, 0);
        var oracle = new Oracle(need, debit, refund);
        // With prepaid V covering close the best loan is zero. Otherwise
        // the first gain must first consume T and must reserve its prefix.
        // Each successful opening can directly finish and repay all T.
        int floor = 0;
        while (floor <= high && !oracle.grows(floor, floor, prepaid, need)) floor++;
        if (floor > high) throw new AssertionError("Invalid original stock");
        final int minimum = floor;
        var expected = minimum == 0 ? Map.<String, Long>of() : Map.of("T", (long) minimum);
        check(original, minimum, stock);
        var budget = new PlanningBudget(0, 100_000, 32L << 20, () -> false, System::nanoTime);
        try (var trial = new SeedOptimization<>(compiler, original, stock, Map.of(), Set.of(), Set.of(), true, budget)) {
            trial.publishTo(p -> check(p, minimum, stock));
            while (!trial.step()) {}
            var p = trial.result();
            check(p, minimum, stock);
            var claim = p.seedOptimality();
            if (!p.seeds().equals(expected) || claim == null || !claim.cardinalityProven() || !claim.quantitiesParetoProven())
                throw new AssertionError("Lost launch bound " + oracle + " stock=" + stock + " order=" + order
                        + " expected=" + expected + " selected=" + p.seeds() + " proof=" + claim);
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("Leaked a seed trial");
    }

    public static void main(String[] args) {
        for (int need : new int[]{2, 3, 4}) for (int debit : new int[]{1, 2, 3})
            for (int refund = 0; refund < debit; refund++) for (int paid = 0; paid <= need; paid++)
                for (int order = 0; order < 6; order++) trial(need, debit, refund, paid, order);
    }
}
