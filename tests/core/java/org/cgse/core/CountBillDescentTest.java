// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;

import static java.math.BigInteger.valueOf;

/** Restricted reallocation has to pay for its new inputs, preserve the
 * final token, and leave a word accepted by the ordinary physical checker. */
public final class CountBillDescentTest {
    private record Sample(GraphPlan<String> plan, Map<String, Long> stock, int p, int q,
                          int output, int consume, int first, int second, long cost) {}

    public static void main(String[] args) {
        var rng = new Random(0x4e657874);
        int improved = 0;
        for (int i = 0; i < 240; i++) {
            int a = 1 + rng.nextInt(16), b = 1 + rng.nextInt(16);
            var sample = sample(a, b, 1 + rng.nextInt(9), 1 + rng.nextInt(7),
                    40 + rng.nextInt(60), 1 + rng.nextInt(4), i % 3 == 0 ? 0 : 99, i % 11 == 0 ? Long.MAX_VALUE : 23);
            var order = new ArrayList<>(sample.plan().recipes().keySet());
            Collections.shuffle(order, rng);
            if (run(sample, order, i % 2 == 0)) improved++;
        }
        if (improved == 0) throw new AssertionError("No co-product exchanges exercised");
        var pinned = sample(1, 1, 1, 1, 5, 4, 96, 12);
        if (run(pinned, List.of("split", "recover", "binder"), true))
            throw new AssertionError("Spent the last returned token");
        refusal(pinned);
        System.out.println("CountBillDescentTest PASS recovered=" + improved);
    }

    private static Sample sample(int p, int q, int output, int consume, int first,
                                 int second, int retained, long cost) {
        var recipes = new LinkedHashMap<String, GraphRecipe<String>>();
        recipes.put("split", recipe("split", List.of(new GraphRecipe.Slot<>("ore", cost)),
                Map.of("product", (long) p, "return", (long) output)));
        recipes.put("binder", recipe("binder", List.of(new GraphRecipe.Slot<>("ore", 1)), Map.of("paste", 1L)));
        recipes.put("recover", recipe("recover", List.of(new GraphRecipe.Slot<>("return", consume),
                new GraphRecipe.Slot<>("paste", 1)), Map.of("product", (long) q)));
        var word = new PlanStep.Sequence(List.of(new PlanStep.Batch("split", first),
                new PlanStep.Batch("binder", second), new PlanStep.Batch("recover", second)));
        var seeds = retained > 0 ? Map.of("return", (long) retained) : Map.<String, Long>of();
        var amount = (long) first * p + (long) second * q;
        var initial = PlanVerifier.initialExact(word, recipes, "product", amount, seeds);
        var missing = Map.of("ore", valueOf(cost).multiply(valueOf(first)).add(valueOf(second)));
        var plan = new GraphPlan<>("product", amount, true, word, recipes, initial, seeds,
                missing, GraphPlan.Result.MISSING_INPUT, 0, 0);
        PlanVerifier.verify(plan.fundedForVerification());
        return new Sample(plan, seeds, p, q, output, consume, first, second, cost);
    }

    private static GraphRecipe<String> recipe(String id, List<GraphRecipe.Slot<String>> slots, Map<String, Long> out) {
        return new GraphRecipe<>(id, id, slots, out);
    }

    private static List<BalancedFlow.Material<String>> model(GraphPlan<String> plan, List<String> order) {
        var rows = new ArrayList<BalancedFlow.Material<String>>();
        for (var key : List.of("product", "return", "paste", "ore")) {
            var row = new BalancedFlow.Material<>(key);
            row.index = rows.size();
            row.raw = key.equals("ore");
            for (int v = 0; v < order.size(); v++) {
                var recipe = plan.recipes().get(order.get(v));
                long net = recipe.outputs().getOrDefault(key, 0L) - recipe.inputs().getOrDefault(key, 0L);
                if (net != 0) {
                    row.term(v, valueOf(net));
                    row.observeLot(Math.abs(net));
                }
            }
            rows.add(row);
        }
        return rows;
    }

    private static boolean run(Sample sample, List<String> ids, boolean retain) {
        var plan = sample.plan();
        if (retain) {
            var index = new PlanCountComputation(plan.steps());
            while (!index.step(null)) {}
            plan.retainCounts(index);
        }
        var budget = budget(16L << 20, new AtomicBoolean());
        var expected = new LinkedHashMap<>(PlanCountComputation.of(plan.steps()));
        // An independent enumeration of exact-output pairs, retaining the
        // final stock, gives the least ore debit on this exchange line.
        var minimum = plan.missingExact().get("ore");
        for (int i = 0; i <= sample.first(); i++) {
            long rest = plan.amount() - (long) i * sample.p();
            if (rest % sample.q() != 0) continue;
            long j = rest / sample.q();
            if ((long) i * sample.output() < j * sample.consume()) continue;
            var bill = valueOf(i).multiply(valueOf(sample.cost())).add(valueOf(j));
            minimum = minimum.min(bill);
        }
        var entries = model(plan, ids);
        var actual = new LinkedHashMap<String, BigInteger>();
        var rules = new ArrayList<GraphRecipe<String>>();
        try (var search = new CountBillDescent<>(entries, sample.stock(), valueOf(plan.amount()), ids.size(),
                ids::get, plan, budget)) {
            while (!search.step()) {}
            var result = search.result();
            if (result == null) throw new AssertionError("Lost exchange");
            for (int i = 0; i < search.active(); i++) {
                int v = search.column(i);
                var id = ids.get(v);
                rules.add(plan.recipes().get(id));
                actual.put(id, result[v]);
            }
        }
        if (!expected.equals(plan.patternTimesExact()) || !actual.keySet().equals(expected.keySet()))
            throw new AssertionError("Changed the old witness or the active support");
        if (!actual.get("binder").equals(actual.get("recover"))) throw new AssertionError("Missing upstream credit");
        var payment = actual.get("split").multiply(valueOf(sample.cost())).add(actual.get("binder"));
        if (!minimum.equals(payment)) throw new AssertionError("Expected " + minimum + ", found " + payment);
        var funded = new LinkedHashMap<String, BigInteger>();
        funded.put("ore", payment);
        sample.stock().forEach((key, q) -> funded.put(key, valueOf(q)));
        var counts = actual.values().toArray(BigInteger[]::new);
        try (var fixed = CountScheduleInput.fixed(rules, Map.of(plan.target(), valueOf(plan.amount())),
                PlanningInventory.exactSnapshot(funded), Set.of(), budget);
             var reverse = new CountReverseSchedule<>(fixed, counts, budget, 100_000)) {
            while (!reverse.step()) {}
            if (reverse.witness() == null) throw new AssertionError("Lost reverse word");
            var needed = PlanVerifier.initialExact(reverse.witness(), plan.recipes(), plan.target(), plan.amount(), plan.seeds());
            needed.forEach((key, n) -> {
                if (n.compareTo(funded.getOrDefault(key, BigInteger.ZERO)) > 0)
                    throw new AssertionError("Unfunded prefix " + key);
            });
            if (!actual.equals(PlanCountComputation.of(reverse.witness()))) throw new AssertionError("Lost runs");
        }
        checkReleased(budget);
        return minimum.compareTo(plan.missingExact().get("ore")) < 0;
    }

    private static void refusal(Sample sample) {
        var plan = sample.plan();
        var ids = new ArrayList<>(plan.recipes().keySet());
        var rows = model(plan, ids);
        for (long bytes : new long[]{128, 6800, 1L << 20}) {
            var stop = new AtomicBoolean();
            var budget = budget(bytes, stop);
            try (var attempt = new CountBillDescent<>(rows, sample.stock(), valueOf(plan.amount()),
                    ids.size(), ids::get, plan, budget)) {
                if (bytes > 6800) stop.set(true);
                try {
                    while (!attempt.step()) {}
                    if (stop.get()) throw new AssertionError("Cancellation ignored");
                } catch (CancellationException expected) {
                    if (!stop.get()) throw expected;
                }
                if (attempt.result() != null) throw new AssertionError("Partial exchange published");
            }
            checkReleased(budget);
        }
    }

    private static PlanningBudget budget(long bytes, AtomicBoolean stop) {
        return new PlanningBudget(0, 1_000_000, 1_000_000, 0, bytes, stop::get, System::nanoTime, true);
    }

    private static void checkReleased(PlanningBudget budget) {
        if (budget.reservedBytes() != 0) throw new AssertionError("Lease retained after release");
    }
}
