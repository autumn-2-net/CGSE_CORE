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
        boundaryQueries();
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
            var ore = new JitRunPositions.Material();
            var charged = new JitRunPositions(word, Set.of("a", "b"), java.util.Map.of(
                    "a", List.of(new JitRunPositions.Debit(ore, BigInteger.TWO)),
                    "b", List.of(new JitRunPositions.Debit(ore, BigInteger.valueOf(7)))));
            var counts = new HashMap<String, Integer>();
            long paid = 0;
            for (int i = 0; i < runs.size(); i++) {
                for (var id : List.of("a", "b", "missing")) {
                    var count = BigInteger.valueOf(counts.getOrDefault(id, 0));
                    if (!positions.before(id, BigInteger.valueOf(i)).equals(count))
                        throw new AssertionError("wrong rank " + id + " at " + i);
                }
                String recipe = runs.get(i);
                if (recipe.equals("other")) continue;
                int rank = counts.merge(recipe, 1, Integer::sum) - 1;
                check(positions, recipe, BigInteger.valueOf(rank), BigInteger.valueOf(i));
                check(charged, recipe, BigInteger.valueOf(rank), BigInteger.valueOf(i));
                for (int n = recipe.equals("a") ? 2 : 7; n > 0; n--) {
                    if (!BigInteger.valueOf(i).equals(charged.firstUnpaid(ore, BigInteger.valueOf(paid++))))
                        throw new AssertionError("crossed a partially paid debit");
                }
            }
            if (charged.firstUnpaid(ore, BigInteger.valueOf(paid)) != null)
                throw new AssertionError("complete word still blocked");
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
        var ore = new JitRunPositions.Material();
        var charged = new JitRunPositions(word, Set.of(), java.util.Map.of(
                "b", List.of(new JitRunPositions.Debit(ore, size))));
        var paid = count.multiply(size);
        if (!width.subtract(BigInteger.ONE).equals(charged.firstUnpaid(ore, paid.subtract(BigInteger.ONE)))
                || !width.add(size).add(BigInteger.valueOf(3)).equals(charged.firstUnpaid(ore, paid))
                || charged.firstUnpaid(ore, paid.shiftLeft(1)) != null)
            throw new AssertionError("lost a high-order copy in the material index");
        check(positions, "b", count.subtract(BigInteger.ONE), width.subtract(BigInteger.ONE));
        check(positions, "b", count, width.add(size).add(BigInteger.valueOf(3)));
        check(positions, "b", count.shiftLeft(1).subtract(BigInteger.ONE),
                width.shiftLeft(1).add(size).subtract(BigInteger.ONE));
    }

    // Compute positions in closed form, independent of the compressed index.
    // Move backwards across repeated subtrees and probe both sides of 2^63.
    private static void boundaryQueries() {
        var random = new SplittableRandom(87039221L);
        var max = BigInteger.valueOf(Long.MAX_VALUE);
        var material = new JitRunPositions.Material();
        for (int sample = 0; sample < 240; sample++) {
            long prefix = (sample & 1) == 0 ? random.nextLong(500) : Long.MAX_VALUE - random.nextLong(500);
            long width = sample % 3 == 0 ? Long.MAX_VALUE : random.nextLong(1, 200);
            var unit = sample % 5 == 0 ? max.shiftLeft(8) : BigInteger.valueOf(random.nextLong(1, 9));
            var runs = BigInteger.valueOf(width);
            var stride = runs.add(BigInteger.valueOf(4));
            var group = new PlanStep.Sequence(List.of(B, new PlanStep.Batch("a", width), B));
            var section = new PlanStep.Repeat(group, Long.MAX_VALUE);
            var word = new PlanStep.Sequence(List.of(new PlanStep.Batch("other", prefix), section, A, section));
            var index = new JitRunPositions(word, Set.of("a"), java.util.Map.of(
                    "a", List.of(new JitRunPositions.Debit(material, unit))));
            var boundary = max.subtract(BigInteger.valueOf(prefix)).divide(stride);
            for (var turn : List.of(max.subtract(BigInteger.ONE), boundary, BigInteger.ZERO, boundary.add(BigInteger.ONE))) {
                for (int copy = 1; copy >= 0; copy--) {
                    var skip = BigInteger.valueOf(copy * 3L);
                    var ordinal = copy == 1 ? turn.add(max) : turn;
                    for (var i : List.of(runs.subtract(BigInteger.ONE), BigInteger.ZERO)) {
                        var rank = ordinal.multiply(runs).add(skip).add(i);
                        var offset = ordinal.multiply(stride).add(skip).add(i).add(BigInteger.valueOf(prefix))
                                .add(BigInteger.TWO);
                        check(index, "a", rank, offset);
                        var cursor = index.cursor("a");
                        if (turn.signum() > 0) cursor.credit(turn.longValueExact(), width);
                        if (copy == 1) {
                            cursor.credit(Long.MAX_VALUE, width);
                            cursor.credit(3, 1);
                        }
                        if (i.signum() > 0) cursor.credit(i.longValueExact(), 1);
                        if (!cursor.next().equals(offset) || !cursor.exact().equals(rank))
                            throw new AssertionError("counter position");
                        var last = rank.add(BigInteger.ONE).multiply(unit).subtract(BigInteger.ONE);
                        if (!index.firstUnpaid(material, rank.multiply(unit)).equals(offset)
                                || !index.firstUnpaid(material, last).equals(offset))
                            throw new AssertionError("split debit");
                        if (rank.bitLength() <= 63 && unit.bitLength() <= 63) {
                            var debit = index.cursor(material);
                            if (rank.signum() > 0) debit.credit(rank.longValueExact(), unit.longValueExact());
                            if (unit.longValueExact() > 1) debit.credit(unit.longValueExact() - 1, 1);
                            if (!debit.next().equals(offset)) throw new AssertionError("debit cursor");
                        }
                    }
                }
            }
            var count = runs.multiply(max).shiftLeft(1).add(BigInteger.valueOf(3));
            if (index.firstUnpaid(material, count.multiply(unit)) != null) throw new AssertionError("credit past end");
            var paid = index.cursor("a");
            paid.credit(Long.MAX_VALUE, width);
            paid.credit(3, 1);
            paid.credit(Long.MAX_VALUE, width);
            if (paid.next() != null) throw new AssertionError("cursor past end");
            long stop = Long.MAX_VALUE - prefix;
            var qr = BigInteger.valueOf(stop).divideAndRemainder(stride);
            var expected = qr[0].multiply(runs).add(qr[1].subtract(BigInteger.TWO).max(BigInteger.ZERO).min(runs));
            if (!index.before("a", max).equals(expected))
                throw new AssertionError("narrow rank in wide word");
        }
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
        if (!positions.before(recipe, expected).equals(rank)
                || !positions.before(recipe, expected.add(BigInteger.ONE)).equals(rank.add(BigInteger.ONE)))
            throw new AssertionError("wrong rank around run " + expected);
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
