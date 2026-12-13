// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

/** Independent operation-by-operation check of a wide column certificate. */
public final class JitWideAnalysisTest {
    private static final long MAX = Long.MAX_VALUE;

    public static void main(String[] args) {
        differential();
        guards();
        ring();
        manySeeds(1, 0, 8, 9);
        manySeeds(2, 0, 8, 6);
        manySeeds(2, 0, 5, 9);
        manySeeds(1, MAX / 2, 6, 9);
        large();
        System.out.println("JitWideAnalysisTest PASS");
    }

    private static void differential() {
        var random = new Random(12408);
        for (int sample = 0; sample < 256; sample++) {
            int blocks = 2 + random.nextInt(12);
            var recipes = new HashMap<String, GraphRecipe<Integer>>();
            var parts = new ArrayList<PlanStep>();
            for (int i = 0; i < blocks; i++) {
                String id = "r" + i;
                var slots = new ArrayList<GraphRecipe.Slot<Integer>>();
                for (int j = 0; j < 2; j++) slots.add(new GraphRecipe.Slot<>(random.nextInt(4), random.nextInt(4) + 1));
                recipes.put(id, new GraphRecipe<>(id, id, slots, Map.of(random.nextInt(4), random.nextInt(10) + 1L)));
                parts.add(new PlanStep.Batch(id, random.nextInt(4) + 1));
            }
            var body = new PlanStep.Sequence(parts);
            var job = new JitWideAnalysis<>(body, recipes);
            check(job.advance(MAX, () -> false) && job.result() != null, "small job");
            var stock = new HashMap<Integer, Long>();
            for (int k = 0; k < 4; k++) stock.put(k, (long) random.nextInt(16));
            // Establish the premise with a serial trace, supplying only
            // shortfalls in addition to the randomized initial margin.
            var trace = new HashMap<>(stock);
            for (int i = 0; i < 11; i++) {
                for (var step : parts) {
                    var batch = (PlanStep.Batch) step;
                    var recipe = recipes.get(batch.recipe());
                    for (int run = 0; run < batch.runs(); run++) {
                        recipe.inputs().forEach((key, n) -> {
                            long left = trace.merge(key, -n, Long::sum);
                            if (left < 0) {
                                stock.merge(key, -left, Long::sum);
                                trace.put(key, 0L);
                            }
                        });
                        recipe.outputs().forEach((key, n) -> trace.merge(key, n, Long::sum));
                    }
                }
            }
            long ceiling = stock.values().stream().mapToLong(Long::longValue).max().orElseThrow();
            long bound = job.result().limit(11, stock::get, ceiling);
            check(bound >= 1 && bound <= 11, "period range");
            for (int k = 1; k <= 11; k++) {
                var paid = new HashMap<>(stock);
                boolean legal = replay(parts, recipes, paid, k);
                check(legal == (k <= bound), "sample " + sample + " width " + k);
                if (legal) {
                    for (int i = k; i < 11; i++) check(replay(parts, recipes, paid, 1), "serial remainder");
                    check(trace.equals(paid), "final balance");
                }
            }
        }
    }

    private static boolean replay(List<PlanStep> parts, Map<String, GraphRecipe<Integer>> recipes,
                                  Map<Integer, Long> stock, int k) {
        for (var step : parts) {
            var batch = (PlanStep.Batch) step;
            var recipe = recipes.get(batch.recipe());
            for (int i = 0; i < k * batch.runs(); i++) {
                for (var input : recipe.inputs().entrySet())
                    if (stock.merge(input.getKey(), -input.getValue(), Long::sum) < 0) return false;
                recipe.outputs().forEach((key, n) -> stock.merge(key, n, Math::addExact));
            }
        }
        return true;
    }

    private static void guards() {
        var from = new GraphRecipe<>("from", "f", List.of(new GraphRecipe.Slot<>("a", 1)), Map.of("b", 1L));
        var read = new GraphRecipe<>("read", "d", List.of(new GraphRecipe.Slot<>("a", 3)), Map.of("a", 3L));
        var back = new GraphRecipe<>("back", "b", List.of(new GraphRecipe.Slot<>("b", 1)), Map.of("a", 1L));
        var recipes = Map.of("from", from, "read", read, "back", back);
        var body = new PlanStep.Sequence(List.of(new PlanStep.Batch("from", 1), new PlanStep.Batch("read", 3),
                new PlanStep.Batch("back", 1)));
        var task = new JitWideAnalysis<>(body, recipes);
        check(task.advance(MAX, () -> false), "done");
        check(task.result().limit(32, key -> key.equals("a") ? 8 : 0, 8) == 5, "payment before same-key return");
        check(task.result().limit(32, key -> key.equals("a") ? 8 : MAX - 2, MAX - 2) == 2, "output headroom");
        check(task.result().limit(32, key -> 4, 4) == 1, "live stock changed");

        var self = new PlanStep.Sequence(List.of(new PlanStep.Batch("read", 3)));
        task = new JitWideAnalysis<>(self, recipes);
        check(task.advance(MAX, () -> false) && task.result().limit(MAX, key -> 3, 3) == MAX / 3, "batch overflow");
        var huge = new GraphRecipe<>("read", "d", List.of(new GraphRecipe.Slot<>("a", MAX)), Map.of("b", 1L));
        task = new JitWideAnalysis<>(self, Map.of("read", huge));
        check(task.advance(MAX, () -> false) && task.result() == null, "delta overflow");
        var config = new GraphRecipe<>("read", "d", List.of(new GraphRecipe.Slot<>("a", 1, 0, true)), Map.of("a", 1L));
        task = new JitWideAnalysis<>(self, Map.of("read", config));
        check(task.advance(MAX, () -> false) && task.result() == null, "configuration");
        var nested = new PlanStep.Sequence(List.of(new PlanStep.Repeat(body, MAX)));
        task = new JitWideAnalysis<>(nested, recipes);
        check(task.advance(MAX, () -> false) && task.result() == null, "opaque subprogram");
    }

    private static void ring() {
        var recipes = new HashMap<String, GraphRecipe<Integer>>();
        var parts = new ArrayList<PlanStep>();
        for (int i = 0; i < 65; i++) {
            String id = "r" + i;
            var results = i == 64 ? Map.of(0, 1L, 65, 1L) : Map.of(i + 1, 1L);
            recipes.put(id, new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>(i, 1)), results));
            parts.add(new PlanStep.Batch(id, 1));
        }
        var task = new JitWideAnalysis<>(new PlanStep.Sequence(parts), recipes);
        check(task.advance(System.nanoTime(), () -> false), "65 blocks fit first checkpoint");
        check(task.result().limit(32, key -> {
            check(key == 0, "unnecessary ring lookup");
            return 8;
        }, 8) == 8, "ring funding");
    }

    /** A thousand independent A -> B -> A pairs share the two dispatches.
     * A first drops by q, B first rises by q, then one unit is returned.
     * Over T turns their net loss/gain is T*(q-1). The middle read proves
     * payment before return even when gross turnover exceeds long. */
    private static void manySeeds(int q, long read, int spare, int room) {
        int turns = 32;
        var forward = new ArrayList<GraphRecipe.Slot<Integer>>();
        var middle = new ArrayList<GraphRecipe.Slot<Integer>>();
        var backward = new ArrayList<GraphRecipe.Slot<Integer>>();
        var b = new HashMap<Integer, Long>();
        var same = new HashMap<Integer, Long>();
        var a = new HashMap<Integer, Long>();
        var funding = new HashMap<Integer, JitWideAnalysis.Funding>();
        long drift = (q - 1L) * turns;
        long initialA = read + spare + drift;
        long initialB = MAX - room - drift;
        var t = BigInteger.valueOf(turns);
        var turnover = BigInteger.valueOf(read).multiply(BigInteger.valueOf(3)).multiply(t);
        var gross = t.multiply(BigInteger.valueOf(q));
        for (int i = 0; i < 1000; i++) {
            forward.add(new GraphRecipe.Slot<>(i, q));
            b.put(i + 1000, (long) q);
            if (read > 0) {
                middle.add(new GraphRecipe.Slot<>(i, read));
                same.put(i, read);
            }
            backward.add(new GraphRecipe.Slot<>(i + 1000, 1));
            a.put(i, 1L);
            var left = BigInteger.valueOf(initialA);
            var right = BigInteger.valueOf(initialB);
            funding.put(i, new JitWideAnalysis.Funding(left.subtract(gross).subtract(turnover),
                    left.add(t).add(turnover)));
            funding.put(i + 1000, new JitWideAnalysis.Funding(right.subtract(t), right.add(gross)));
        }
        var recipes = new HashMap<String, GraphRecipe<Integer>>();
        recipes.put("f", new GraphRecipe<>("f", "f", forward, b));
        recipes.put("b", new GraphRecipe<>("b", "b", backward, a));
        var parts = new ArrayList<PlanStep>();
        parts.add(new PlanStep.Batch("f", 1));
        if (read > 0) {
            recipes.put("m", new GraphRecipe<>("m", "m", middle, same));
            parts.add(new PlanStep.Batch("m", 3));
        }
        parts.add(new PlanStep.Batch("b", 1));
        var body = new PlanStep.Sequence(parts);
        long expected = Math.min(spare, room);
        var proof = finish(new JitWideAnalysis<>(body, recipes, turns, Map.copyOf(funding)));
        check(proof.funded(), "order-specific certificate");
        check(proof.limit(turns, key -> { throw new AssertionError("unfolded key " + key); }, MAX) == expected,
                "offline width");
        for (long k = 1; k <= expected; k++) {
            long used = (turns - k) * (q - 1L);
            check(initialA - used - q * k >= read && MAX - initialB - used >= q * k, "last eligible boundary");
        }
        var live = finish(new JitWideAnalysis<>(body, recipes));
        check(!live.funded(), "structural certificate");
        check(live.limit(turns, key -> key < 1000 ? initialA : initialB, MAX) ==
                Math.min(initialA - read, MAX - initialB) / q, "unbounded structural replay");

        // Unrelated settlement makes two static bounds unavailable. Preserve
        // dynamic checks for these keys, without rereading all other seeds.
        funding.put(0, new JitWideAnalysis.Funding(null, null));
        funding.put(1000, new JitWideAnalysis.Funding(null, null));
        proof = finish(new JitWideAnalysis<>(body, recipes, turns, Map.copyOf(funding)));
        int[] reads = {0};
        long bound = proof.limit(3, key -> {
            check(key == 0 || key == 1000, "unrelated forecast");
            reads[0]++;
            return key == 0 ? read + q * 3L : MAX - q * 2L;
        }, MAX);
        check(bound == 2 && reads[0] <= 3, "streaming capacity");
    }

    private static JitWideAnalysis.Proof<Integer> finish(JitWideAnalysis<Integer> task) {
        for (int i = 0; i < 100; i++) {
            long before = task.bytes();
            boolean done = task.advance(MAX, () -> false);
            check(task.bytes() - before < 512L << 10, "slice charge");
            if (done) {
                check(task.result() != null, "too many distinct guards");
                return task.result();
            }
        }
        throw new AssertionError("analysis stalled");
    }

    private static void large() {
        var slots = new ArrayList<GraphRecipe.Slot<Integer>>();
        for (int i = 0; i < 100_000; i++) slots.add(new GraphRecipe.Slot<>(i, 1));
        var feed = new GraphRecipe<>("feed", "f", slots, Map.of(-1, 1L));
        var sink = new GraphRecipe<>("sink", "s", List.of(new GraphRecipe.Slot<>(-1, 1)), Map.of(-2, 1L));
        var body = new PlanStep.Sequence(List.of(new PlanStep.Batch("feed", 1), new PlanStep.Batch("sink", 1)));
        var recipes = Map.of("feed", feed, "sink", sink);
        var task = new JitWideAnalysis<>(body, recipes);
        check(!task.advance(System.nanoTime(), () -> false) && task.result() == null, "must yield inside inputs");
        check(task.bytes() > 1000 && task.bytes() < 100_000, "deadline checkpoint");
        check(task.advance(MAX, () -> true) && task.result() == null, "cancel");
        task = new JitWideAnalysis<>(body, recipes);
        int slices = 0;
        while (true) {
            long before = task.bytes();
            check(++slices < 1000, "resume stalled");
            boolean done = task.advance(MAX, () -> false);
            check(task.bytes() - before <= 450_000, "slice storage");
            if (done) break;
        }
        check(slices >= 49 && task.bytes() > 10_000_000 && task.result() != null, "sliced analysis");
        check(task.result().bytes() < 1024, "retained graph in proof");
        check(task.result().limit(32, key -> { throw new AssertionError("rescanned feed"); }, 32) == 32,
                "monotone feed");
        System.out.println("100000 inputs, slices=" + slices + ", analysis bytes=" + task.bytes()
                + ", proof bytes=" + task.result().bytes());
    }

    private static void check(boolean pass, String reason) {
        if (!pass) throw new AssertionError(reason);
    }
}
