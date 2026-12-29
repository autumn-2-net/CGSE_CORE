// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;

/** A consumed dispatch configuration must not turn an ordering hint into a proof. */
public final class CountScheduleBatchOrderTest {
    public static void main(String[] args) {
        // The first sink can spend the only seed. The return chain needs
        // that seed to fund all the sinks before they can join.
        checkOrder(32, 8, 1, 32, false, true, 4L << 20);
        checkOrder(32, 8, 5, 160, true, true, 4L << 20);
        checkOrder(32, 8, 1, 31, false, false, 4L << 20);
        checkOrder(32, 8, 1, 31, true, false, 4L << 20);
        // The readiness index cannot fit. Preserve the ordinary order repair.
        checkOrder(2, 2, 1, 2, false, true, 22L << 10);
        cancellation(false);
        cancellation(true);
        System.out.println("CountScheduleBatchOrderTest passed");
    }

    // Stop at every checkpoint, including the optional allocation after
    // building the base index for a single-resource component.
    private static void cancellation(boolean external) {
        var rules = List.of(
                new GraphRecipe<>("sink", "sink", List.of(new GraphRecipe.Slot<>("seed", 1),
                        new GraphRecipe.Slot<>("config", 1, 1, true, false)), Map.of("T", 1L)),
                new GraphRecipe<>("one", "one", List.of(new GraphRecipe.Slot<>("seed", 1)), Map.of("seed", 2L)),
                new GraphRecipe<>("two", "two", List.of(new GraphRecipe.Slot<>("seed", 1)), Map.of("seed", 2L)));
        var counts = new BigInteger[] {BigInteger.ONE, BigInteger.ONE, BigInteger.ONE};
        for (int stop = 1; ; stop++) {
            int[] left = {stop};
            var budget = new PlanningBudget(0, 100_000, 2L << 20, () -> --left[0] <= 0, System::nanoTime);
            try (var input = CountScheduleInput.fixed(rules, Map.of("T", BigInteger.ONE), Map.of("seed", 1L, "config", 1L),
                    external ? Set.of("config") : Set.of(), budget);
                 var work = new CountSchedule<>(input, counts, budget).preferComponents()) {
                while (!work.step()) { }
                if (work.result() != CountSchedule.Result.WITNESS) throw new AssertionError("Lost funded order");
                return;
            } catch (CancellationException expected) {
                if (left[0] > 0) throw expected;
            } finally {
                if (budget.reservedBytes() != 0) throw new AssertionError("Cancellation leak at " + stop);
            }
        }
    }

    private static void checkOrder(int width, int depth, int copies, long supply,
                                   boolean produce, boolean expected, long bytes) {
        var rules = new ArrayList<GraphRecipe<String>>();
        var parts = new ArrayList<GraphRecipe.Slot<String>>();
        if (produce) rules.add(new GraphRecipe<>("charge", "charge",
                List.of(new GraphRecipe.Slot<>("ore", 1)), Map.of("config", supply)));
        for (int i = 0; i < width; i++) {
            String part = "part" + i;
            parts.add(new GraphRecipe.Slot<>(part, 1));
            rules.add(new GraphRecipe<>(part, part, List.of(new GraphRecipe.Slot<>("seed", 1),
                    new GraphRecipe.Slot<>("config", 1, 1, true, false)), Map.of(part, 1L)));
        }
        for (int i = 0; i < depth; i++) {
            String from = i == 0 ? "seed" : "link" + (i - 1);
            String to = i + 1 == depth ? "seed" : "link" + i;
            rules.add(width / 2 + i + (produce ? 1 : 0), new GraphRecipe<>("turn" + i, "turn" + i,
                    List.of(new GraphRecipe.Slot<>(from, 1)), Map.of(to, i + 1 == depth ? (long) width * copies : 1L)));
        }
        rules.add(new GraphRecipe<>("join", "join", parts, Map.of("T", 1L)));
        var counts = rules.stream().map(rule -> rule.id().startsWith("part") || rule.id().equals("join") ?
                BigInteger.valueOf(copies) : BigInteger.ONE).toArray(BigInteger[]::new);
        var stock = produce ? Map.of("seed", 1L, "ore", 1L) : Map.of("seed", 1L, "config", supply);
        var budget = new PlanningBudget(0, 200_000, bytes, () -> false, System::nanoTime);
        try (var input = CountScheduleInput.fixed(rules, Map.of("T", BigInteger.valueOf(copies)), stock, Set.of(), budget)) {
            for (boolean externalAllowed : List.of(false, true)) {
                try (var topology = new CountScheduleTopology<>(input, counts, budget, externalAllowed)) {
                    while (!topology.step()) { }
                    if (topology.available() || topology.result() != null)
                        throw new AssertionError("Finite dispatch configuration entered strict topology");
                }
            }
            try (var work = new CountSchedule<>(input, counts, budget).retainWitnessForAssembly()) {
                while (!work.step()) { }
                var wanted = expected ? CountSchedule.Result.WITNESS : CountSchedule.Result.UNKNOWN;
                if (work.result() != wanted) throw new AssertionError("Expected " + wanted + ", got " + work.result());
                if (expected) {
                    replay(work.witness(), stock, rules, counts, copies);
                    if (width > 2) {
                        if (!work.retryAfterRejectedWitness()) throw new AssertionError("Lost ordinary orders");
                        while (!work.step()) { }
                        if (work.result() == CountSchedule.Result.DEAD) throw new AssertionError("Rejected order became a cut");
                        if (work.witness() != null) replay(work.witness(), stock, rules, counts, copies);
                    }
                } else if (work.witness() != null) throw new AssertionError("Unfunded word");
            }
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("Leaked schedule memory");
    }

    // Independent serial replay. These recipes never return an input in
    // the same push. Charge each configuration once per physical batch.
    private static void replay(PlanStep word, Map<String, Long> stock, List<GraphRecipe<String>> rules,
                               BigInteger[] counts, int copies) {
        var bindings = new LinkedHashMap<String, GraphRecipe<String>>();
        var remaining = new HashMap<String, Long>();
        for (int i = 0; i < rules.size(); i++) {
            bindings.put(rules.get(i).id(), rules.get(i));
            remaining.put(rules.get(i).id(), counts[i].longValueExact());
        }
        var inventory = new HashMap<>(stock);
        execute(word, bindings, remaining, inventory);
        if (remaining.values().stream().anyMatch(amount -> amount != 0) ||
                inventory.getOrDefault("T", 0L) != copies) throw new AssertionError("Incorrect fixed multiset");
        PlanVerifier.verify(new GraphPlan<>("T", copies, false, word, bindings, stock, Map.of(), Map.of(),
                GraphPlan.Result.FEASIBLE_NOT_PROVEN_OPTIMAL, 0, 0));
    }

    private static void execute(PlanStep step, Map<String, GraphRecipe<String>> bindings,
                                Map<String, Long> remaining, Map<String, Long> stock) {
        if (step instanceof PlanStep.Sequence sequence) {
            for (var child : sequence.children()) execute(child, bindings, remaining, stock);
        } else if (step instanceof PlanStep.Repeat repeat) {
            for (long i = 0; i < repeat.times(); i++) execute(repeat.body(), bindings, remaining, stock);
        } else {
            var batch = (PlanStep.Batch) step;
            var rule = bindings.get(batch.recipe());
            if (remaining.merge(rule.id(), -batch.runs(), Long::sum) < 0) throw new AssertionError("Extra dispatch");
            for (var slot : rule.slots()) {
                long amount = slot.amount() * (slot.configuration() ? 1 : batch.runs());
                if (stock.merge(slot.key(), -amount, Long::sum) < 0) throw new AssertionError("Short " + slot.key());
            }
            rule.outputs().forEach((key, amount) -> stock.merge(key, amount * batch.runs(), Long::sum));
        }
    }
}
