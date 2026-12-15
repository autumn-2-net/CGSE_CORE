// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

public final class JitGraphSchedulerTest {
    private static final long MAX = Long.MAX_VALUE;
    private static final Map<String, GraphRecipe<String>> RECIPES = Map.of(
            "r", recipe("r", "A", "B", 1),
            "t", recipe("t", "B", "A", 2),
            "back", recipe("back", "B", "A", 1),
            "end", recipe("end", "A", "Z", 1));

    private static GraphRecipe<String> recipe(String id, String from, String to, long amount) {
        return new GraphRecipe<>(id, "binding-" + id, List.of(new GraphRecipe.Slot<>(from, 1)), Map.of(to, amount));
    }

    private static GraphPlan<String> plan(PlanStep root) {
        return new GraphPlan<>("Z", 1, false, root, RECIPES, Map.of("A", 1L), Map.of(), Map.of(),
                GraphPlan.Result.FEASIBLE, 0, 0);
    }

    private static PlanStep.Batch batch(String id, long n) { return new PlanStep.Batch(id, n); }

    public static void main(String[] args) {
        var steps = new PlanStep.Sequence(List.of(batch("r", 1), batch("t", 1), batch("end", 3)));
        var order = plan(steps);
        var scheduler = new JitGraphScheduler<>(order, steps);
        check(scheduler.poll(0).recipe().equals("r") && scheduler.atHead());
        scheduler.retry(2);
        check(scheduler.poll(0).recipe().equals("t"));
        scheduler.blocked("B");
        check(scheduler.poll(0).recipe().equals("end") && !scheduler.atHead());
        check(scheduler.limit(3, key -> 1) == 0 && scheduler.limit(3, key -> 3) == 2);
        check(scheduler.limit(1, key -> 3) == 1 && scheduler.snapshot().equals(steps));
        var restored = new JitGraphScheduler<>(order, scheduler.snapshot());
        check(restored.poll(0).equals(batch("r", 1)));
        scheduler.accepted(2);
        check(scheduler.poll(0).equals(batch("end", 1)) && scheduler.limit(1, key -> 1) == 0);
        scheduler.retry(3);
        check(scheduler.poll(1) == null && scheduler.poll(2).recipe().equals("r"));
        scheduler.accepted(1);
        scheduler.resourceChanged("B");
        check(scheduler.poll(2).recipe().equals("t"));
        scheduler.accepted(1);
        check(scheduler.poll(3).recipe().equals("end") && scheduler.limit(1, key -> 1) == 1);
        scheduler.accepted(1);
        check(scheduler.finished());

        var peak = new PlanStep.Sequence(List.of(batch("back", 1), batch("end", 1), batch("back", 1)));
        scheduler = new JitGraphScheduler<>(plan(peak), peak);
        scheduler.poll(0);
        scheduler.retry(1);
        scheduler.poll(0);
        scheduler.retry(1);
        scheduler.poll(0);
        check(scheduler.limit(1, k -> k.equals("A") ? MAX - 1 : 2) == 0);
        check(scheduler.limit(1, k -> k.equals("A") ? MAX - 2 : 2) == 1);

        var merged = new PlanStep.Sequence(List.of(batch("r", MAX - 3), batch("r", 3), batch("r", 1)));
        scheduler = new JitGraphScheduler<>(plan(merged), merged);
        check(scheduler.poll(12).equals(batch("r", MAX)));
        scheduler.blocked("A");
        check(scheduler.poll(12).equals(batch("r", 1)));
        scheduler.blocked("A");
        check(scheduler.poll(31) == null && scheduler.poll(32).equals(batch("r", MAX)));
        scheduler.accepted(MAX);
        scheduler.resourceChanged("A");
        check(scheduler.poll(32).equals(batch("r", 1)));

        var variants = new java.util.LinkedHashMap<>(RECIPES);
        var many = new ArrayList<PlanStep>();
        for (int i = 0; i < 513; i++) {
            String id = "end" + i;
            variants.put(id, recipe(id, "A", "Z", 1));
            many.add(batch(id, 1));
        }
        many.add(batch("back", 1));
        var wide = new PlanStep.Sequence(many);
        var wideOrder = new GraphPlan<>("Z", 513, false, wide, variants, Map.of("A", 513L, "B", 1L),
                Map.of(), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
        scheduler = new JitGraphScheduler<>(wideOrder, wide);
        for (int i = 0; i < 513; i++) {
            check(scheduler.poll(0).recipe().equals("end" + i));
            scheduler.blocked("A");
        }
        check(scheduler.poll(0).recipe().equals("back"));
        scheduler.accepted(1);
        scheduler.resourceChanged("other");
        check(scheduler.poll(0) == null);
        scheduler.resourceChanged("A");
        for (int i = 0; i < 513; i++) {
            check(scheduler.poll(0).recipe().equals("end" + i));
            scheduler.accepted(1);
        }
        check(scheduler.finished());

        var loop = new PlanStep.Repeat(new PlanStep.Sequence(List.of(batch("r", 1), batch("back", 1))), MAX);
        scheduler = new JitGraphScheduler<>(plan(loop), loop);
        check(scheduler.poll(0).equals(batch("r", MAX)));
        check(scheduler.limit(MAX, key -> key.equals("A") ? 97 : 0) == 97);
        scheduler.accepted(31);
        check(scheduler.poll(0).equals(batch("back", 31)));
        var remaining = scheduler.snapshot();
        check(PlanCountComputation.of(remaining).get("r").equals(BigInteger.valueOf(MAX - 31)));
        check(PlanCountComputation.of(remaining).get("back").equals(BigInteger.valueOf(MAX)));
        scheduler = new JitGraphScheduler<>(plan(loop), remaining);
        check(scheduler.poll(0).equals(batch("back", 31)));
        scheduler.accepted(31);
        check(scheduler.poll(1).equals(batch("r", MAX - 31)));
        scheduler = new JitGraphScheduler<>(plan(loop), loop);
        check(scheduler.poll(0).equals(batch("r", MAX)) && scheduler.limit(1, key -> 1L) == 1);

        var nested = new PlanStep.Repeat(loop, MAX);
        scheduler = new JitGraphScheduler<>(plan(nested), nested);
        check(scheduler.poll(0).equals(batch("r", 1)));
        scheduler.accepted(1);
        check(PlanCountComputation.of(scheduler.snapshot()).get("r")
                .equals(BigInteger.valueOf(MAX).pow(2).subtract(BigInteger.ONE)));
        comparePrefixes();
        System.out.println("JIT scheduler passed: 96 differential orders, prefix, peak, retry, snapshot, 513 wakeups, period, nested repeat");
    }

    // Compare the sparse cap with an independent unit-by-unit replay for every prefix length.
    // With tiny stocks the upper capacity cannot bind here (covered separately above).
    private static void comparePrefixes() {
        var random = new java.util.Random(77123);
        var ids = List.of("r", "t", "back", "end");
        for (int sample = 0; sample < 96; sample++) {
            var word = new ArrayList<PlanStep>();
            while (word.size() < 12) {
                var id = ids.get(random.nextInt(ids.size()));
                if (!word.isEmpty() && ((PlanStep.Batch) word.get(word.size() - 1)).recipe().equals(id)) continue;
                word.add(batch(id, 1 + random.nextInt(4)));
            }
            var root = new PlanStep.Sequence(word);
            var stock = new java.util.HashMap<String, Long>();
            SequenceSummary.of(root, RECIPES).required().forEach((k, n) -> stock.put(k, n.longValueExact()));
            var scheduler = new JitGraphScheduler<>(plan(root), root);
            int position = 0, checks = 0;
            while (!scheduler.finished()) {
                check(++checks <= 576);
                var candidate = scheduler.poll(0);
                check(candidate.equals(word.get(position)));
                long paid = stock.getOrDefault(RECIPES.get(candidate.recipe()).slots().get(0).key(), 0L);
                long requested = Math.min(candidate.runs(), paid);
                long expected = 0;
                for (int count = 1; count <= requested; count++) {
                    var trial = new java.util.HashMap<>(stock);
                    apply(trial, candidate, count);
                    boolean valid = true;
                    for (int i = 0; i < word.size() && valid; i++) {
                        var part = (PlanStep.Batch) word.get(i);
                        valid = apply(trial, part, part.runs() - (i == position ? count : 0));
                    }
                    if (valid) expected = count;
                }
                long allowed = scheduler.limit(requested, key -> stock.getOrDefault(key, 0L));
                check(allowed == expected);
                if (allowed == 0) {
                    scheduler.retry(0);
                    position++;
                } else {
                    long accepted = 1 + random.nextInt((int) allowed);
                    check(apply(stock, candidate, accepted));
                    scheduler.accepted(accepted);
                    if (accepted == candidate.runs()) word.remove(position);
                    else {
                        word.set(position, batch(candidate.recipe(), candidate.runs() - accepted));
                        position++;
                    }
                }
                if (position == word.size()) position = 0;
            }
            check(word.isEmpty());
        }
    }

    private static boolean apply(Map<String, Long> stock, PlanStep.Batch part, long runs) {
        var recipe = RECIPES.get(part.recipe());
        for (int i = 0; i < runs; i++) {
            for (var entry : recipe.inputs().entrySet())
                if (stock.merge(entry.getKey(), -entry.getValue(), Long::sum) < 0) return false;
            recipe.outputs().forEach((key, amount) -> stock.merge(key, amount, Long::sum));
        }
        return true;
    }

    private static void check(boolean value) {
        if (!value) throw new AssertionError();
    }
}
