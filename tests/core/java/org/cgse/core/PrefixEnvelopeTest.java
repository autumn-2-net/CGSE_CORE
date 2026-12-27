// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;

/** Compare batched physical replay with the immutable, one-step composition laws. */
public final class PrefixEnvelopeTest {
    private static final long[] VALUES = {0, 1, 2, 9, 1L << 39, Long.MAX_VALUE};

    public static void main(String[] args) {
        nestedRemainder();
        highWaterMarks();
        var random = new SplittableRandom(833549107L);
        int cases = args.length == 0 ? 256 : Integer.parseInt(args[0]);
        for (int trial = 0; trial < cases; trial++) {
            var rules = new LinkedHashMap<String, GraphRecipe<Integer>>();
            var steps = new ArrayList<PlanStep>();
            var refs = new ArrayList<SequenceSummary<Integer>>();
            for (int id = 0; id < 6; id++) {
                var in = stock(random);
                var out = stock(random);
                var inputs = new ArrayList<GraphRecipe.Slot<Integer>>();
                in.forEach((key, n) -> inputs.add(new GraphRecipe.Slot<>(key, n)));
                String name = "r" + id;
                var recipe = new GraphRecipe<>(name, name, inputs, out);
                rules.put(name, recipe);
                long runs = size(random);
                steps.add(new PlanStep.Batch(name, runs));
                refs.add(SequenceSummary.recipe(recipe).repeat(runs));
            }
            int latest = 0;
            for (int i = 0; i < 10; i++) {
                long n = size(random);
                int j = random.nextInt(steps.size());
                if (random.nextBoolean()) {
                    steps.add(new PlanStep.Sequence(List.of(steps.get(latest), steps.get(j), steps.get(latest))));
                    refs.add(refs.get(latest).then(refs.get(j)).then(refs.get(latest)));
                } else {
                    steps.add(new PlanStep.Repeat(steps.get(latest), n));
                    refs.add(refs.get(latest).repeat(n));
                }
                latest = steps.size() - 1;
            }
            var witness = steps.get(latest);
            var ref = refs.get(latest);
            var actual = SequenceSummary.of(witness, rules);
            if (!ref.equals(actual) || !List.copyOf(ref.keys()).equals(List.copyOf(actual.keys())))
                throw new AssertionError("prefix table " + trial);

            int target = random.nextInt(8);
            long amount = size(random);
            var seeds = stock(random);
            seeds.put(8, 3L);
            var keys = ref.keys();
            keys.add(target);
            keys.addAll(seeds.keySet());
            var initial = new LinkedHashMap<Integer, BigInteger>();
            for (int k : keys) {
                var goal = BigInteger.valueOf(seeds.getOrDefault(k, 0L));
                if (k == target) goal = goal.add(BigInteger.valueOf(amount));
                var required = ref.required(k).max(goal.subtract(ref.delta(k)));
                if (required.signum() > 0) initial.put(k, required);
            }
            var paid = PlanVerifier.initialExact(witness, rules, target, amount, seeds);
            if (!paid.equals(initial) || !List.copyOf(paid.keySet()).equals(List.copyOf(initial.keySet())))
                throw new AssertionError("initial inventory " + trial);
        }
        try {
            PlanVerifier.initialExact(new PlanStep.Repeat(new PlanStep.Batch("unknown", 0), 0),
                    Map.of(), 2, 1, Map.of());
            throw new AssertionError("unknown rule in an empty repeat");
        } catch (IllegalArgumentException expected) {
            if (!expected.getMessage().contains("unknown")) throw expected;
        }
    }

    private static void highWaterMarks() {
        var add = new GraphRecipe<>("up", "up", List.of(new GraphRecipe.Slot<>("a", 1)), Map.of("b", 1L));
        var take = new GraphRecipe<>("down", "down", List.of(new GraphRecipe.Slot<>("b", 1)), Map.of("a", 1L));
        var rules = Map.of("up", add, "down", take);
        var rise = new PlanStep.Batch("up", Long.MAX_VALUE);
        var fall = new PlanStep.Batch("down", Long.MAX_VALUE);
        var pulse = new PlanStep.Sequence(List.of(new PlanStep.Batch("up", 1), new PlanStep.Batch("down", 1)));
        // Both joins exceed a long at an interior boundary despite representable endpoints.
        var stock = BigInteger.valueOf(Long.MAX_VALUE);
        var high = stock.add(BigInteger.ONE);
        var crest = SequenceSummary.of(new PlanStep.Sequence(List.of(rise, pulse, fall)), rules);
        if (!crest.required("a").equals(high) || !crest.peak("b").equals(high)
                || crest.required("b").signum() != 0 || crest.delta("b").signum() != 0)
            throw new AssertionError("interior stock peak");
        var left = SequenceSummary.of(new PlanStep.Sequence(List.of(pulse, fall)), rules);
        if (!left.required("b").equals(stock) || !left.peak("b").equals(BigInteger.ONE))
            throw new AssertionError("lift left");
        var right = SequenceSummary.of(new PlanStep.Sequence(List.of(rise, pulse)), rules);
        if (!right.required("a").equals(high) || !right.peak("b").equals(high))
            throw new AssertionError("lift right");
        var stacked = new PlanStep.Repeat(new PlanStep.Sequence(List.of(pulse, fall)), Long.MAX_VALUE);
        var paid = PlanVerifier.initialExact(stacked, rules, "b", 1, Map.of("b", 1L));
        if (!paid.equals(Map.of("a", BigInteger.ONE, "b", stock.multiply(stock).add(BigInteger.TWO))))
            throw new AssertionError("goal and final reserve");
    }

    private static void nestedRemainder() {
        PlanStep word = new PlanStep.Sequence(List.of(new PlanStep.Batch("x", 2), new PlanStep.Batch("y", 3)));
        int depth = 64;
        for (int i = 0; i < depth; i++) word = new PlanStep.Repeat(word, Long.MAX_VALUE);
        var copies = BigInteger.valueOf(Long.MAX_VALUE).pow(depth);
        var xs = copies.multiply(BigInteger.TWO);
        var ys = copies.multiply(BigInteger.valueOf(3)).subtract(BigInteger.ONE);
        var x = new GraphRecipe<>("x", "x", List.of(new GraphRecipe.Slot<>("q", 1)), Map.of("p", 1L));
        var y = new GraphRecipe<>("y", "y", List.of(new GraphRecipe.Slot<>("p", 1)), Map.of("q", 1L));
        for (var paid : List.of(BigInteger.ONE, xs.subtract(BigInteger.ONE), xs)) {
            var rest = JitResidualWord.remove(word, Map.of("x", paid, "y", BigInteger.ONE));
            var left = xs.subtract(paid);
            var counts = PlanCountComputation.of(rest);
            if (!counts.getOrDefault("x", BigInteger.ZERO).equals(left) || !counts.get("y").equals(ys))
                throw new AssertionError("residual counts");
            var index = new JitRunPositions(rest, counts.keySet());
            if (!index.position("y", ys.subtract(BigInteger.ONE)).equals(left.add(ys).subtract(BigInteger.ONE)))
                throw new AssertionError("last run");
            var summary = SequenceSummary.of(rest, Map.of("x", x, "y", y));
            if (!summary.delta("p").equals(left.subtract(ys))) throw new AssertionError("residual balance");
        }
    }

    private static long size(SplittableRandom random) {
        return VALUES[random.nextInt(VALUES.length)];
    }

    private static Map<Integer, Long> stock(SplittableRandom random) {
        var result = new LinkedHashMap<Integer, Long>();
        for (int k = 0; k < 6; k++) {
            if (random.nextBoolean()) result.put(k, Math.max(1, size(random)));
        }
        if (result.isEmpty()) result.put(0, 1L);
        return result;
    }
}
