// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

/** Compare against literal run deletion on small words and exact arithmetic on compressed ones. */
public final class JitResidualWordTest {
    private static final PlanStep.Batch A = new PlanStep.Batch("a", 3), B = new PlanStep.Batch("b", 1);

    public static void main(String[] args) {
        var pair = new PlanStep.Sequence(List.of(A, B));
        var twice = new PlanStep.Sequence(List.of(pair, pair));
        check(JitResidualWord.remove(twice, Map.of("a", BigInteger.ZERO)) == twice, "unchanged word");
        check(JitResidualWord.remove(new PlanStep.Repeat(twice, 0), Map.of())
                .equals(new PlanStep.Sequence(List.of())), "empty input");
        check(JitResidualWord.remove(twice, Map.of("a", BigInteger.valueOf(3), "b", BigInteger.ONE)) == pair,
                "untouched second copy");
        check(word(JitResidualWord.remove(twice, Map.of("a", BigInteger.valueOf(4)))).equals("baab"), "partial");
        check(JitResidualWord.remove(twice, Map.of("a", BigInteger.valueOf(6), "b", BigInteger.TWO))
                .equals(new PlanStep.Sequence(List.of())), "empty residual");
        invalid(twice, "a", -1);
        invalid(twice, "b", 3);
        invalid(twice, "absent", 1);
        randomWords();
        repeatedBatches();
        consecutivePeriods();
        huge(pair);
        wide();
        System.out.println("JitResidualWordTest PASS");
    }

    private static void consecutivePeriods() {
        var zero = new PlanStep.Batch("b", 0);
        var first = new PlanStep.Repeat(new PlanStep.Sequence(List.of(A, B, A)), 3);
        var second = new PlanStep.Repeat(new PlanStep.Sequence(List.of(B, A, zero)), 4);
        var witness = new PlanStep.Sequence(List.of(first, zero, B, new PlanStep.Repeat(B, 2),
                new PlanStep.Repeat(A, 0), A, second));
        // Delete each binding's own prefix, including payments spanning
        // unlike periods and payments ending exactly between periods.
        var full = word(witness);
        for (int a = 0; a <= 33; a++) {
            for (int b = 0; b <= 10; b++) {
                int leftA = a, leftB = b;
                var expected = new StringBuilder();
                for (char c : full.toCharArray()) {
                    if ((c == 'a' ? leftA-- : leftB--) <= 0) expected.append(c);
                }
                var cuts = Map.of("a", BigInteger.valueOf(a), "b", BigInteger.valueOf(b));
                check(word(JitResidualWord.remove(witness, cuts)).contentEquals(expected), "period boundary");
            }
        }
        invalid(witness, "a", 34);
        invalid(witness, "b", 11);

        var batch = new PlanStep.Batch("a", Long.MAX_VALUE);
        var wide = new PlanStep.Sequence(List.of(
                new PlanStep.Repeat(new PlanStep.Sequence(List.of(batch, B)), Long.MAX_VALUE),
                new PlanStep.Repeat(batch, Long.MAX_VALUE)));
        var m = BigInteger.valueOf(Long.MAX_VALUE);
        var cuts = Map.of("a", m.multiply(m).shiftLeft(1).subtract(BigInteger.TWO), "b", m.subtract(BigInteger.TWO));
        check(word(JitResidualWord.remove(wide, cuts)).equals("bbaa"), "wide period carry");
    }

    private static void randomWords() {
        var random = new Random(20261215);
        for (int sample = 0; sample < 500; sample++) {
            var pool = new ArrayList<PlanStep>();
            for (String id : List.of("a", "b", "c", "d", "a"))
                pool.add(new PlanStep.Batch(id, random.nextInt(5)));
            for (int depth = 0; depth < 6; depth++) {
                var shared = pool.get(random.nextInt(pool.size()));
                var other = pool.get(random.nextInt(pool.size()));
                var body = new PlanStep.Sequence(List.of(shared, other, shared));
                pool.add(new PlanStep.Repeat(body, random.nextInt(4)));
            }
            var input = new PlanStep.Sequence(pool);
            String original = word(input);
            var remaining = new int[4];
            for (int i = 0; i < original.length(); i++) remaining[original.charAt(i) - 'a']++;
            var accepted = new LinkedHashMap<String, BigInteger>();
            for (int i = 0; i < remaining.length; i++) {
                remaining[i] = random.nextInt(remaining[i] + 1);
                accepted.put(String.valueOf((char) ('a' + i)), BigInteger.valueOf(remaining[i]));
            }
            var expected = new StringBuilder();
            for (int i = 0; i < original.length(); i++) {
                char c = original.charAt(i);
                if (remaining[c - 'a']-- <= 0) expected.append(c);
            }
            var result = JitResidualWord.remove(input, Map.copyOf(accepted));
            check(word(result).contentEquals(expected), "wrong order at sample " + sample);
        }
    }

    private static void repeatedBatches() {
        var random = new Random(18290751);
        for (int sample = 0; sample < 1200; sample++) {
            var batches = new ArrayList<PlanStep>();
            int width = 1 + random.nextInt(18);
            for (int j = 0; j < width; j++) {
                String id = String.valueOf((char) ('a' + random.nextInt(5)));
                batches.add(new PlanStep.Batch(id, random.nextInt(6)));
            }
            var body = new PlanStep.Sequence(batches);
            int turns = random.nextInt(16);
            var cuts = new LinkedHashMap<String, BigInteger>();
            for (PlanStep input : List.of(body, new PlanStep.Repeat(body, turns))) {
                var text = word(input);
                var retained = new StringBuilder();
                int[] remaining = new int[5];
                for (int i = 0; i < text.length(); i++) remaining[text.charAt(i) - 'a']++;
                for (int i = 0; i < remaining.length; i++) {
                    remaining[i] = random.nextInt(remaining[i] + 1);
                    cuts.put(String.valueOf((char) ('a' + i)), BigInteger.valueOf(remaining[i]));
                }
                for (int i = 0; i < text.length(); i++) {
                    char c = text.charAt(i);
                    if (remaining[c - 'a']-- <= 0) retained.append(c);
                }
                var actual = JitResidualWord.remove(input, Map.copyOf(cuts));
                check(word(actual).contentEquals(retained), "flat/repeated batch order " + sample);
            }
        }

        long max = Long.MAX_VALUE;
        var wide = new PlanStep.Batch("a", max);
        var body = new PlanStep.Sequence(List.of(wide, B, wide, A, B));
        var perTurn = BigInteger.valueOf(max).shiftLeft(1).add(BigInteger.valueOf(3));
        var whole = new PlanStep.Repeat(body, max);
        var allA = perTurn.multiply(BigInteger.valueOf(max));
        var allB = BigInteger.valueOf(max).shiftLeft(1);
        var tail = JitResidualWord.remove(whole, Map.of(
                "a", allA.subtract(BigInteger.valueOf(4)), "b", allB.subtract(BigInteger.valueOf(3))));
        check(word(tail).equals("bbaaaab"), "late cut through second wide batch");
        var sparse = JitResidualWord.remove(whole, Map.of("a", allA));
        check(PlanCountComputation.of(sparse).equals(Map.of("b", allB)) && nodes(sparse) < 10,
                "retained all turns of just one binding");
        check(word(JitResidualWord.remove(body, Map.of("a", perTurn))).equals("bb"), "wide flat cuts");
        invalid(body, "absent", 1);
        invalid(body, "b", 3);
        invalid(new PlanStep.Repeat(body, 0), "a", 1);
        invalid(new PlanStep.Repeat(body, 2), "b", 5);
        invalid(new PlanStep.Repeat(body, 2), "absent", 1);
        try {
            JitResidualWord.remove(whole, Map.of("a", allA.add(BigInteger.ONE)));
            throw new AssertionError("wide excess accepted");
        } catch (IllegalArgumentException expected) { /* invalid prefix */ }
    }

    private static void huge(PlanStep pair) {
        PlanStep word = pair;
        for (int i = 0; i < 120; i++) word = new PlanStep.Sequence(List.of(word, word));
        var turns = BigInteger.ONE.shiftLeft(120);
        var tail = JitResidualWord.remove(word, Map.of(
                "a", turns.multiply(BigInteger.valueOf(3)).subtract(BigInteger.valueOf(4)),
                "b", turns.subtract(BigInteger.valueOf(3))));
        check(word(tail).equals("babaaab"), "shared 2^120 tail");

        long max = Long.MAX_VALUE;
        var single = new PlanStep.Repeat(new PlanStep.Batch("a", max), max);
        var square = BigInteger.valueOf(max).pow(2);
        check(word(JitResidualWord.remove(single, Map.of("a", square.subtract(BigInteger.ONE))))
                .equals("a"), "final partial run");
        check(JitResidualWord.remove(single, Map.of("a", square)).equals(new PlanStep.Sequence(List.of())),
                "full huge debit");
        var nested = new PlanStep.Repeat(new PlanStep.Repeat(pair, max), max);
        turns = square;
        var residual = JitResidualWord.remove(nested, Map.of("a", turns.add(BigInteger.ONE)));
        check(PlanCountComputation.of(residual).equals(Map.of(
                "a", turns.shiftLeft(1).subtract(BigInteger.ONE), "b", turns)), "long overflow");
        check(nodes(residual) < 40, "nested repeats expanded");

        PlanStep chain = B;
        for (int i = 0; i < 10000; i++) chain = new PlanStep.Sequence(List.of(chain, B));
        check(word(JitResidualWord.remove(chain, Map.of("b", BigInteger.valueOf(9999)))).equals("bb"), "deep chain");
    }

    private static void wide() {
        int width = 2048;
        var body = new ArrayList<PlanStep>();
        var accepted = new LinkedHashMap<String, BigInteger>();
        var expected = new LinkedHashMap<String, BigInteger>();
        for (int i = 0; i < width; i++) {
            String id = "r" + i;
            body.add(new PlanStep.Batch(id, 1));
            accepted.put(id, BigInteger.valueOf(i + 1));
            expected.put(id, BigInteger.valueOf(width - i));
        }
        var loop = new PlanStep.Repeat(new PlanStep.Sequence(body), width + 1);
        var residual = JitResidualWord.remove(loop, accepted);
        check(PlanCountComputation.of(residual).equals(expected), "staggered counts");
        check(nodes(residual) < width * 24, "rebuilt the entire word at every cut");
    }

    private static int nodes(PlanStep step) {
        var seen = new IdentityHashMap<PlanStep, Boolean>();
        var stack = new ArrayDeque<PlanStep>();
        stack.push(step);
        while (!stack.isEmpty()) {
            var next = stack.pop();
            if (seen.put(next, true) != null) continue;
            if (next instanceof PlanStep.Sequence s) stack.addAll(s.children());
            if (next instanceof PlanStep.Repeat r) stack.push(r.body());
        }
        return seen.size();
    }

    private static String word(PlanStep step) {
        if (step instanceof PlanStep.Batch b) return b.recipe().repeat(Math.toIntExact(b.runs()));
        if (step instanceof PlanStep.Repeat r) return word(r.body()).repeat(Math.toIntExact(r.times()));
        var result = new StringBuilder();
        for (var child : ((PlanStep.Sequence) step).children()) result.append(word(child));
        return result.toString();
    }

    private static void invalid(PlanStep witness, String id, int count) {
        try {
            JitResidualWord.remove(witness, Map.of(id, BigInteger.valueOf(count)));
            throw new AssertionError("invalid count accepted");
        } catch (IllegalArgumentException expected) { /* invalid prefix */ }
    }

    private static void check(boolean ok, String reason) {
        if (!ok) throw new AssertionError(reason);
    }
}
