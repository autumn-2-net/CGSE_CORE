// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;

import static java.math.BigInteger.ONE;
import static java.math.BigInteger.ZERO;
import static java.math.BigInteger.valueOf;

/** The oracle fires physical batches. Neither a count assignment nor the cut generator decides executability. */
public final class ReturnedStockBoundsTest {
    private static int checks;

    private static PlanningBudget budget() {
        return new PlanningBudget(0, 1_000_000, 1_000_000, 8192, 64L << 20, () -> false, System::nanoTime, true);
    }

    private static List<ExactLinearProgram.Constraint> rows(List<GraphRecipe<Integer>> recipes,
            Map<Integer, Long> stock, Set<Integer> external) {
        var b = budget();
        try (var model = RecipeCountModel.forShell(recipes, Map.of(4, ONE), stock, external, b);
             var returns = new ReturnedStockBounds<>(model)) {
            while (!returns.step()) {}
            return returns.cuts();
        } finally {
            if (b.reservedBytes() != 0) throw new AssertionError(b.reservedBytes());
        }
    }

    private static GraphRecipe<Integer> rule(String id, int from, long use, int to, long yield) {
        return new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>(from, use)), Map.of(to, yield));
    }

    private static void bypass() {
        var stock = Map.of(0, 6L);
        var direct = rule("one", 0, 3, 0, 1);
        if (!rows(List.of(direct), stock, Set.of()).equals(List.of(new ExactLinearProgram.Constraint(
                Map.of(0, valueOf(2)), valueOf(5))))) throw new AssertionError("final direct return");
        var recipes = new ArrayList<>(List.of(rule("load", 0, 3, 1, 1), rule("pass", 1, 1, 2, 1),
                rule("unload", 2, 1, 0, 1)));
        if (!rows(recipes, stock, Set.of()).equals(List.of(new ExactLinearProgram.Constraint(
                Map.of(0, valueOf(2)), valueOf(5))))) throw new AssertionError("final indirect return");
        recipes.add(rule("empty", 2, 1, 4, 1));
        if (!rows(recipes, stock, Set.of()).isEmpty()) throw new AssertionError("outlet must invalidate the entire cut");
        var wide = PlanningInventory.exactSnapshot(Map.of(0, ONE.shiftLeft(110)));
        var row = rows(List.of(direct), wide, Set.of()).get(0);
        if (!row.upper().equals(ONE.shiftLeft(110).subtract(ONE))) throw new AssertionError(row);
    }

    private static void visit(List<GraphRecipe<Integer>> recipes, List<ExactLinearProgram.Constraint> rows,
                              Set<Integer> external, long[] held, int[] counts, int left) {
        for (var row : rows) {
            BigInteger use = ZERO;
            for (var term : row.terms().entrySet())
                use = use.add(term.getValue().multiply(valueOf(counts[term.getKey()])));
            if (use.compareTo(row.upper()) > 0) throw new AssertionError(recipes + " " + row + " " + use);
            checks++;
        }
        if (left == 0) return;
        for (int i = 0; i < recipes.size(); i++) {
            var r = recipes.get(i);
            run: for (int batch = 1; batch <= Math.min(2, left); batch++) {
                long[] next = held.clone();
                for (var slot : r.slots()) {
                    if (external.contains(slot.key())) continue;
                    next[slot.key()] -= slot.amount() * (slot.configuration() ? 1 : batch);
                    if (next[slot.key()] < 0) continue run;
                }
                for (var slot : r.slots()) if (slot.reusable() && !external.contains(slot.key())) next[slot.key()] += slot.amount();
                for (var out : r.executionOutputs().entrySet()) next[out.getKey()] += out.getValue() * batch;
                counts[i] += batch;
                visit(recipes, rows, external, next, counts, left - batch);
                counts[i] -= batch;
            }
        }
    }

    private static void generated() {
        var random = new Random(0x5eb18L);
        for (int sample = 0; sample < 420; sample++) {
            List<GraphRecipe<Integer>> rules = new ArrayList<>();
            Map<Integer, Long> stock = new LinkedHashMap<>();
            long[] held = new long[5];
            for (int i = 0; i < 4; i++) stock.put(i, held[i] = random.nextInt(7));
            for (int i = 0; i < 5; i++) {
                String id = "r" + i;
                int in = random.nextInt(4);
                List<GraphRecipe.Slot<Integer>> slots = new ArrayList<>();
                slots.add(new GraphRecipe.Slot<>(in, 1 + random.nextInt(3)));
                Map<Integer, Long> out = new LinkedHashMap<>();
                out.put(random.nextBoolean() ? in : random.nextInt(5), 1L);
                if (random.nextBoolean()) {
                    int k = random.nextInt(4);
                    int mode = random.nextInt(3);
                    slots.add(new GraphRecipe.Slot<>(k, 1, -1, mode > 0, mode == 2));
                    if (mode == 2) out.merge(k, 1L, Long::sum);
                }
                rules.add(new GraphRecipe<>(id, id, slots, out));
            }
            Set<Integer> external = sample % 3 == 0 ? Set.of(random.nextInt(4)) : Set.of();
            var cuts = rows(rules, stock, external);
            if (!cuts.isEmpty()) visit(rules, cuts, external, held, new int[rules.size()], 4);
        }
        if (checks < 10_000) throw new AssertionError("insufficient coverage " + checks);
        System.out.println("Checked return inequalities on executable prefixes " + checks);
    }

    // Try every order. Redeeming whole receipts immediately maximizes the
    // usable balance at every prefix since no other recipe consumes them.
    private static int enumerate(int[] cost, int[] credit, int used, int balance, int need) {
        if (used == (1 << cost.length) - 1) return need;
        int best = Integer.MAX_VALUE;
        for (int i = 0; i < cost.length; i++) if ((used & 1 << i) == 0) {
            int paid = balance - cost[i];
            int add = Math.max(0, -paid);
            best = Math.min(best, enumerate(cost, credit, used | 1 << i, paid + add + credit[i], need + add));
        }
        return best;
    }

    private static void refunds() {
        var random = new Random(58133);
        for (int sample = 0; sample < 384; sample++) {
            int ratio = 1 + random.nextInt(7), lot = 1 + random.nextInt(8);
            int[] cost = new int[6], credit = new int[6];
            int loose = random.nextInt(2 * lot);
            var rules = new ArrayList<GraphRecipe<Integer>>();
            var need = new LinkedHashMap<Integer, BigInteger>();
            var bindings = new LinkedHashMap<String, GraphRecipe<Integer>>();
            for (int i = 0; i < cost.length; i++) {
                int q = 1 + random.nextInt(11);
                credit[i] = q * ratio;
                cost[i] = credit[i] + 1 + random.nextInt(11);
                need.put(2 + i, ONE);
                rules.add(new GraphRecipe<>("m" + i, "m" + i, List.of(new GraphRecipe.Slot<>(0, cost[i])),
                        Map.of(1, (long) q * lot, 2 + i, 1L)));
            }
            rules.add(rule("redeem", 1, lot, 0, ratio));
            rules.forEach(r -> bindings.put(r.id(), r));
            int exact = enumerate(cost, credit, 0, loose / lot * ratio, 0);
            for (int missing = 0; missing <= 1; missing++) {
                var low = new BigInteger[]{ONE, ONE, ONE, ONE, ONE, ONE, ZERO};
                var stock = Map.of(0, (long) exact - missing, 1, (long) loose);
                var b = budget();
                try (var model = RecipeCountModel.forShell(rules, need, stock, Set.of(), b)) {
                    int first = model.rowKeys.indexOf(0), second = model.rowKeys.indexOf(1);
                    var bound = new ReturnPrefixBound<>(model, low, first, second);
                    while (!bound.step()) {}
                    if (bound.blocked() != (missing > 0)) throw new AssertionError("prefix " + sample);
                    var body = new SharedReturnPeriod<>(rules, need, stock, 1, 9, 1,
                            false, Set.of(0, 1), Set.of(), b);
                    while (!body.step()) {}
                    try (var fold = new SummaryComputation<>(body.result(), bindings, b)) {
                        while (!fold.step()) {}
                        if (fold.result().required(0).intValueExact() != exact ||
                                fold.result().required(1).intValueExact() > loose)
                            throw new AssertionError("bad loan " + sample + " " + fold.result());
                        for (var key : need.keySet())
                            if (!ONE.equals(fold.result().delta(key))) throw new AssertionError("lost delivery");
                    }
                }
                if (b.reservedBytes() != 0) throw new AssertionError("unreleased " + b.reservedBytes());
            }
        }
        System.out.println("Checked 384 different return pools, 720 orders each");
    }

    public static void main(String[] args) {
        bypass();
        generated();
        refunds();
    }
}
