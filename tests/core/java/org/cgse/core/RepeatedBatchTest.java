// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

public final class RepeatedBatchTest {
    private static final BigInteger MAX = BigInteger.valueOf(Long.MAX_VALUE);
    private static int checks;

    public static void main(String[] args) {
        var a = new GraphRecipe<>("a", "a", List.of(new GraphRecipe.Slot<>("raw", 13)), Map.of("mid", 37L));
        var b = new GraphRecipe<>("b", "b", List.of(new GraphRecipe.Slot<>("mid", 41)), Map.of("target", 23L));
        var c = new GraphRecipe<>("c", "c", List.of(new GraphRecipe.Slot<>("mid", 10)), Map.of("mid", 3L, "target", 7L));
        var recipes = Map.of("a", a, "b", b, "c", c);
        long[] sizes = {0, 1, 2, Integer.MAX_VALUE, Long.MAX_VALUE};
        for (var name : List.of("a", "b", "c")) for (long size : sizes) for (long copies : sizes)
            for (long tail : sizes) for (String end : List.of(name, "c".equals(name) ? "a" : "c")) {
                var head = new PlanStep.Repeat(new PlanStep.Batch(name, size), copies);
                var span = new PlanStep.Sequence(List.of(head, new PlanStep.Batch(end, tail)));
                var word = new PlanStep.Sequence(List.of(span, new PlanStep.Batch("b", 4),
                        new PlanStep.Repeat(span, Long.MAX_VALUE), head, span));
                var first = BigInteger.valueOf(size).multiply(BigInteger.valueOf(copies));
                var expected = new LinkedHashMap<String, BigInteger>();
                BigInteger weight = MAX.add(BigInteger.TWO);
                if (first.signum() > 0) expected.put(name, first.multiply(weight.add(BigInteger.ONE)));
                if (tail > 0) expected.merge(end, BigInteger.valueOf(tail).multiply(weight), BigInteger::add);
                expected.merge("b", BigInteger.valueOf(4), BigInteger::add);
                checkWord(word, recipes, expected);
            }
        var wide = MAX.pow(4).add(BigInteger.TEN);
        checkWord(new PlanStep.Sequence(List.of(PlanStep.batch("a", wide), PlanStep.batch("b", wide))),
                recipes, Map.of("a", wide, "b", wide));
        verifyBindings(a, recipes);
        System.out.println("RepeatedBatchTest PASS checks=" + checks);
    }

    private static PlanningBudget budget() {
        return new PlanningBudget(0, 1_000_000, 16L << 20, () -> false, System::nanoTime);
    }

    private static void checkWord(PlanStep step, Map<String, GraphRecipe<String>> recipes,
                                  Map<String, BigInteger> expected) {
        var budget = budget();
        var count = new PlanCountComputation(step);
        boolean done;
        do {
            long begin = budget.nodes();
            done = count.step(budget);
            check(budget.nodes() - begin <= 32, "Unbounded count traversal");
        } while (!done);
        check(count.result().equals(expected), "Wrong shared run count");
        var reference = SequenceSummary.of(step, recipes);
        try (var fold = new SummaryComputation<>(step, recipes, budget)) {
            do {
                long begin = budget.nodes();
                done = fold.step();
                check(budget.nodes() - begin <= 33, "Unbounded span fold");
            } while (!done);
            var actual = fold.result();
            for (var key : List.of("raw", "mid", "target")) {
                check(actual.required(key).equals(reference.required(key)), "Prefix " + key);
                check(actual.delta(key).equals(reference.delta(key)), "Delta " + key);
                check(actual.peak(key).equals(reference.peak(key)), "Peak " + key);
            }
        }
        check(budget.reservedBytes() == 0, "Retained summary scratch");
    }

    private static void verifyBindings(GraphRecipe<String> a, Map<String, GraphRecipe<String>> recipes) {
        var size = MAX.multiply(MAX).add(BigInteger.ONE);
        PlanStep word = new PlanStep.Sequence(List.of(PlanStep.batch("a", size)));
        var bill = Map.of("raw", size.multiply(BigInteger.valueOf(13)));
        var plan = new GraphPlan<>("mid", 1, false, word, recipes, bill, Map.of(), bill, PlanningStatus.refill(false), 0, 0);
        var other = new GraphRecipe<>("a", a.binding(), List.of(new GraphRecipe.Slot<>("raw", 14)), a.outputs());
        var changed = new GraphPlan<>("mid", 1, false, word, Map.of("a", other),
                bill, Map.of(), Map.of(), PlanningStatus.funded(), 0, 0);
        try (var check = new PlanVerification<>(plan.fundedForVerification(), budget())) {
            check(check.checkedFold(plan) == null, "Incomplete fold escaped");
            while (!check.step()) {}
            var copy = plan.withSeedOptimality(new GraphPlan.SeedOptimality(0, 0, true, true, true));
            check(check.checkedFold(copy) == check.summary(), "Lost unchanged seed search bindings");
            check(check.checkedFold(changed) == null, "Same name with different quantities reused");
            check(!plan.status().executable() && !copy.status().executable() && copy.missingExact().equals(bill), "Published hypothetical stock");
        }
        try (var reject = new PlanVerification<>(changed, budget())) {
            while (!reject.step()) {}
            throw new AssertionError("Accepted unfunded wide run");
        } catch (IllegalArgumentException expected) {
            check(expected.getMessage().contains("raw"), "Wrong unfunded input");
        }
    }

    private static void check(boolean condition, String message) {
        checks++;
        if (!condition) throw new AssertionError(message);
    }
}
