// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.SplittableRandom;

public final class JitRunPositionsTest {
    private static final PlanStep A = new PlanStep.Batch("a", 3);
    private static final PlanStep B = new PlanStep.Batch("b", 2);

    public static void main(String[] args) {
        differential();
        powers();
        deep();
        System.out.println("JitRunPositionsTest PASS");
    }

    private static void differential() {
        var random = new SplittableRandom(20261215);
        for (int sample = 0; sample < 128; sample++) {
            var nodes = new ArrayList<PlanStep>(List.of(A, B, new PlanStep.Batch("other", 5),
                    new PlanStep.Batch("a", 0), new PlanStep.Sequence(List.of())));
            for (int i = 0; i < 12; i++) {
                var first = nodes.get(random.nextInt(nodes.size()));
                var second = nodes.get(random.nextInt(nodes.size()));
                nodes.add(random.nextBoolean() ? new PlanStep.Repeat(first, random.nextInt(4))
                        : new PlanStep.Sequence(List.of(first, second, first)));
            }
            var word = new PlanStep.Sequence(nodes);
            var runs = new ArrayList<String>();
            expand(word, runs);
            var positions = new JitRunPositions(word, Set.of("a", "b", "missing"));
            var counts = new HashMap<String, Integer>();
            for (int i = 0; i < runs.size(); i++) {
                String recipe = runs.get(i);
                if (recipe.equals("other")) continue;
                int rank = counts.merge(recipe, 1, Integer::sum) - 1;
                check(positions, recipe, BigInteger.valueOf(rank), BigInteger.valueOf(i));
            }
            counts.forEach((id, count) -> invalid(positions, id, count));
            invalid(positions, "a", -1);
            invalid(positions, "other", 0);
            invalid(positions, "missing", 0);
        }
        invalid(new JitRunPositions(A, Set.of()), "a", 0);
        invalid(new JitRunPositions(new PlanStep.Repeat(A, 0), Set.of("a")), "a", 0);
        check(new JitRunPositions(A, Set.of("a")), "a", BigInteger.TWO, BigInteger.TWO);
    }

    // Direct expansion is limited to the small generated words.
    private static void expand(PlanStep step, List<String> result) {
        if (step instanceof PlanStep.Batch batch) {
            for (long i = 0; i < batch.runs(); i++) result.add(batch.recipe());
        } else if (step instanceof PlanStep.Repeat r) {
            for (long i = 0; i < r.times(); i++) expand(r.body(), result);
        } else for (var child : ((PlanStep.Sequence) step).children()) expand(child, result);
    }

    private static void powers() {
        PlanStep shared = new PlanStep.Sequence(List.of(A, B));
        for (int i = 0; i < 4096; i++) shared = new PlanStep.Sequence(List.of(shared, shared));
        var huge = new PlanStep.Repeat(new PlanStep.Repeat(shared, Long.MAX_VALUE), 1_000_000);
        var gap = new PlanStep.Batch("gap", Long.MAX_VALUE);
        var word = new PlanStep.Sequence(List.of(huge, gap, huge));
        var positions = new JitRunPositions(word, Set.of("b"));
        var size = BigInteger.valueOf(Long.MAX_VALUE);
        var copies = size.multiply(BigInteger.valueOf(1_000_000)).shiftLeft(4096);
        var width = copies.multiply(BigInteger.valueOf(5));
        var count = copies.shiftLeft(1);
        check(positions, "b", count.subtract(BigInteger.ONE), width.subtract(BigInteger.ONE));
        check(positions, "b", count, width.add(size).add(BigInteger.valueOf(3)));
        check(positions, "b", count.shiftLeft(1).subtract(BigInteger.ONE),
                width.shiftLeft(1).add(size).subtract(BigInteger.ONE));
    }

    private static void deep() {
        PlanStep word = A;
        var tracked = new HashSet<String>();
        tracked.add("b");
        int depth = 20000;
        for (int i = 0; i < depth; i++) {
            String recipe = "k" + i;
            tracked.add(recipe);
            word = new PlanStep.Sequence(List.of(word, new PlanStep.Batch(recipe, 1), B));
        }
        var positions = new JitRunPositions(word, tracked);
        tracked.clear();
        for (int i = depth - 1; i >= 0; i--) {
            check(positions, "k" + i, BigInteger.ZERO, BigInteger.valueOf(3L + i * 3L));
            check(positions, "b", BigInteger.valueOf(i * 2L + 1), BigInteger.valueOf(5L + i * 3L));
        }
    }

    private static void check(JitRunPositions positions, String recipe, BigInteger rank, BigInteger expected) {
        var actual = positions.position(recipe, rank);
        if (!expected.equals(actual))
            throw new AssertionError(recipe + " #" + rank + " expected " + expected + " got " + actual);
    }

    private static void invalid(JitRunPositions positions, String recipe, int index) {
        try {
            positions.position(recipe, BigInteger.valueOf(index));
            throw new AssertionError("accepted " + recipe + " #" + index);
        } catch (IndexOutOfBoundsException expected) { /* rejected */ }
    }
}
