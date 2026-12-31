// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;

/** Independent dense-vector oracle over sparse bills and end obligations.
 * Each physical word spends an unpaid token, may borrow stocked raw inputs,
 * and delivers both a unit and enough byproducts to meet its named reserves. */
public final class ReceiptRelationTest {
    private static final Map<String, Long> STOCK = Map.of("x", 1L, "y", 1L);
    private static final int STATES = 81;

    private static void set(Map<String, Long> values, String key, int n) {
        if (n > 0) values.put(key, (long) n);
    }
    private static GraphPlan<String> word(int id, List<GraphRecipe<String>> recipes, boolean stale) {
        int x = id % 3, y = id / 3 % 3, p = id / 9 % 3, q = id / 27;
        var input = new LinkedHashMap<String, Long>();
        var bill = new LinkedHashMap<String, Long>();
        var seeds = new LinkedHashMap<String, Long>();
        if (x > y) set(input, "x", x);
        input.put("fee", 1L);
        set(input, "y", y);
        set(input, "x", x);
        if (stale) bill.putAll(input);
        else {
            set(bill, "x", x - 1);
            set(bill, "y", y - 1);
            bill.put("fee", 1L);
        }
        set(seeds, "p", p);
        set(seeds, "q", q);
        var recipe = recipes.get(id);
        return new GraphPlan<>("unit", 1, false, new PlanStep.Batch(recipe.id(), 1), Map.of(recipe.id(), recipe),
                input, seeds, bill, GraphPlan.Result.MISSING_INPUT, 0, 0);
    }

    private static boolean covers(int a, int b) {
        for (int i = 0; i < 4; i++, a /= 3, b /= 3) if (a % 3 > b % 3) return false;
        return true;
    }
    private static int key(GraphPlan<String> p) {
        var a = p.initialExact();
        return a.getOrDefault("x", java.math.BigInteger.ZERO).intValueExact()
                + 3 * a.getOrDefault("y", java.math.BigInteger.ZERO).intValueExact()
                + 9 * p.seeds().getOrDefault("p", 0L).intValue()
                + 27 * p.seeds().getOrDefault("q", 0L).intValue();
    }
    private static void collect(GraphPlan<String> p, Set<Integer> ids) {
        int id = key(p);
        if (!ids.add(id)) throw new AssertionError("Duplicate family " + id);
        var expected = new HashMap<>(Map.of("fee", 1L));
        set(expected, "x", id % 3 - 1);
        set(expected, "y", id / 3 % 3 - 1);
        if (!p.missing().equals(expected)) throw new AssertionError("Unpaid bill " + p.missing());
        PlanVerifier.verify(p.fundedForVerification());
    }
    private static void pair(GraphCompiler<String> c, List<GraphRecipe<String>> recipes,
                             int a, int b, boolean imported) {
        var saved = word(a, recipes, false);
        var candidate = word(b, recipes, imported);
        var budget = new PlanningBudget(0, 4096, 1L << 20, () -> false, System::nanoTime);
        try (var book = new PaymentBook<>(c, imported ? candidate : saved, STOCK,
                Set.of(), Map.of(), Set.of(), true, k -> false, budget)) {
            book.offer(saved, false);
            while (book.busy()) book.step();
            if (book.result() == null) throw new AssertionError("Missing initial witness");
            book.offer(candidate, false);
            GraphPlan<String> previous = null;
            do {
                book.step();
                var head = book.result();
                if (previous == head && book.busy()) continue;
                previous = head;
                var ids = new HashSet<Integer>();
                collect(head, ids);
                for (var other : head.alternatives()) collect(other, ids);
                if (!ids.contains(a) && !covers(b, a)) throw new AssertionError("Dropped an incomparable leader");
                if (book.receipt() == null) {
                    if (book.busy()) continue;
                    throw new AssertionError("Rejected a paid word");
                }
                var expected = covers(a, b) ? Set.of(a) : covers(b, a) ? Set.of(b) : Set.of(a, b);
                if (!expected.equals(ids)) throw new AssertionError(a + "/" + b + " got " + ids);
            } while (book.busy());
            if (!book.result().alternativesCompared() || book.result().alternativesLimited())
                throw new AssertionError("Unsettled pair");
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("Leaked workspace");
    }

    private static void evidence(GraphCompiler<String> compiler, List<GraphRecipe<String>> recipes) {
        // The fee is necessary for every recipe. Only the incumbent has a
        // receipt for this fact. Both words meet the two explicit reserves.
        var priced = word(2 * 9 + 27, recipes, false)
                .withRefillOptimality(new GraphPlan.RefillOptimality(true, true));
        var lean = word(9 + 27, recipes, false);
        var trade = word(9 + 2 * 27, recipes, false);
        var required = Map.of("p", 1L, "q", 1L);
        for (var second : List.of(lean, trade)) for (var saved : List.of(priced, second))
            for (boolean replay : List.of(false, true)) {
                var next = saved == priced ? second : priced;
                var budget = new PlanningBudget(0, 4096, 1L << 20, () -> false, System::nanoTime);
                try (var work = new RefillPublication<>(saved, next, budget)) {
                    if (replay) work.recheck(new RefillWitnessCheck<>(compiler, STOCK, Set.of(),
                            required, Set.of(), true, budget));
                    boolean done;
                    do {
                        done = work.step();
                        var result = work.result();
                        if (!done && result.alternatives().isEmpty()) continue;
                        var expected = second == lean ? lean : saved;
                        if (!PlanRetention.sameWitness(result, expected) || result.alternatives().size() != 1)
                            throw new AssertionError("Lost payment or changed an incomparable preference");
                        for (var member : List.of(result, result.alternatives().get(0))) {
                            if ((member.refillOptimality() != null) != PlanRetention.sameWitness(priced, member))
                                throw new AssertionError("Price evidence moved between physical words");
                            PlanVerifier.verify(member.fundedForVerification());
                        }
                    } while (!done);
                }
                if (budget.reservedBytes() != 0) throw new AssertionError("Leaked comparison");
            }
        var budget = new PlanningBudget(0, 4096, 1L << 20, () -> false, System::nanoTime);
        try (var work = new RefillPublication<>(priced, lean, budget)) {
            work.recheck(new RefillWitnessCheck<>(compiler, STOCK, Set.of(), priced.seeds(), Set.of(), true, budget));
            while (!work.step()) {}
            if (!PlanRetention.sameWitness(work.result(), priced) || !work.result().alternatives().isEmpty())
                throw new AssertionError("Improvement omitted a required reserve");
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("Leaked rejection");
    }

    public static void main(String[] args) {
        var recipes = new ArrayList<GraphRecipe<String>>();
        for (int id = 0; id < STATES; id++) {
            var input = new LinkedHashMap<String, Long>();
            input.put("fee", 1L);
            set(input, "x", id % 3);
            set(input, "y", id / 3 % 3);
            recipes.add(MissingMaterialExpansionTest.recipe("r" + id, input,
                    Map.of("unit", 1L, "p", 2L, "q", 2L)));
        }
        var compiler = new GraphCompiler<>(recipes);
        evidence(compiler, recipes);
        for (int a = 0; a < STATES; a++)
            for (int b = 0; b < STATES; b++) {
                pair(compiler, recipes, a, b, false);
                pair(compiler, recipes, a, b, true);
            }
    }
}
