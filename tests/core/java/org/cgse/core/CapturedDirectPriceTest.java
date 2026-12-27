// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import org.cgse.core.CapturedBounds.Order;
import org.cgse.core.CapturedBounds.Price;
import org.cgse.core.CapturedBounds.Rule;
import org.cgse.core.CapturedRecipe.Amount;
import org.cgse.core.CapturedRecipe.Candidate;
import org.cgse.core.CapturedRecipe.Input;

import static java.math.BigInteger.*;
import static org.cgse.core.CapturedProof.Claim.*;

/** The continuous relaxation alone cannot separate this order. Exercise both producer orders. */
public final class CapturedDirectPriceTest {
    private static final int T = 0, A = 1;
    private static final Order<Integer> ORDER = new Order<>(T, 5, Map.of(A, 7L), Set.of(), Map.of(), true);
    private static final Map<Integer, BigInteger> BILL = Map.of(A, ONE);

    public static void main(String[] args) {
        var cheap = recipe(4);
        var expensive = recipe(6);
        for (var rules : List.of(List.of(cheap, expensive), List.of(expensive, cheap))) {
            var bounds = new CapturedBounds<>(rules, ORDER, () -> {}, n -> {});
            check(!bounds.blocked(Map.of(), null, null), "one firing is initially affordable");
            var units = bounds.new Units();
            // Seven A can pay one 4 or 6, but never two firings. Eight can pay two 4s.
            // The LP admits 5/3 of a firing, consuming 20/3 A. The last odd A is unusable.
            var known = new Price<>(Map.of(A, valueOf(3)), valueOf(4));
            check(bounds.deficit(known).equals(ONE.negate()), "continuous gap");
            check(units.gap(known).equals(TWO), "integer gap");
            check(units.excess(known, TWO, BILL).equals(valueOf(4)), "integer bill excess");
            check(units.marginal(known, A, BILL).equals(valueOf(6)), "last paid unit");
            for (var bill : List.of(BILL, Map.<Integer, BigInteger>of())) {
                var price = units.direct(bill);
                check(price.present(), "lost direct price");
                check(price.of(A).multiply(valueOf(4)).equals(price.gross().multiply(valueOf(3))),
                        "direct price must use the cheapest cost per target in " + rules + ", got " + price);
                check(units.gap(price).signum() > 0, "integer separator lost");
                for (var rule : rules) check(bounds.admits(price, rule), "direct price rejects one target producer");
            }
            certify(rules);
        }
        System.out.println("CapturedDirectPriceTest PASS");
    }

    private static Rule<Integer> recipe(int units) {
        var c = new Candidate<>(new Amount<>(A, units), null, false);
        return new Rule<>(List.of(new Input<>(1, List.of(c))), List.of(new Amount<>(T, 3)), false);
    }

    private static void certify(List<Rule<Integer>> rules) {
        var entries = new ArrayList<CapturedCatalog.Entry<Integer>>();
        for (var rule : rules) {
            String id = "r" + rule.inputs().get(0).candidates().get(0).stack().amount();
            entries.add(new CapturedCatalog.Entry<>(id, id, new CapturedRecipe<>(rule.inputs(), rule.outputs(), false, false)));
        }
        var recipe = new GraphRecipe<>("r4#0", "r4", List.of(new GraphRecipe.Slot<>(A, 4, 0)), Map.of(T, 3L));
        var plan = new GraphPlan<>(T, 5, false, new PlanStep.Batch("r4#0", 2), Map.of("r4#0", recipe),
                Map.of(A, 8L), Map.of(), BILL, GraphPlan.Result.MISSING_INPUT, 0, 0);
        var budget = new PlanningBudget(60_000, 1_000_000, 32L << 20, () -> false, () -> 0L);
        try (var work = new CapturedCertification<>(entries, ORDER, plan, budget)) {
            int steps = 0;
            while (!work.step()) check(++steps < 4096, "certificate continuation stalled");
            check(work.paid().claims().containsAll(Set.of(ORIGINAL_INFEASIBLE, REFILL_TYPES, REFILL_PARETO)),
                    "lost raw-unit certificate " + work.paid());
        }
        check(budget.reservedBytes() == 0, "certification retained workspace");
    }

    private static void check(boolean pass, String reason) {
        if (!pass) throw new AssertionError(reason);
    }
}
