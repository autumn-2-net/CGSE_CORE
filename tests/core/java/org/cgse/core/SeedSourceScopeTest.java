// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.util.*;

/** Full supplier scans and indexed restart supports must imply identical reserves. */
public final class SeedSourceScopeTest {
    private static final long LIMIT = 1_000_000;
    private static long cases, obligations, coldWork, hotWork, fullWork;

    private record Sample(Map<Integer, Long> lost, long work, long peak) {}

    private static Sample check(Collection<GraphRecipe<Integer>> catalog, Set<String> excluded,
                                SequenceSummary<Integer> word, Map<Integer, Long> stock,
                                Set<Integer> external, int target, long amount, long writes, long limit) {
        var b = new PlanningBudget(0, limit, LIMIT, writes, 32L << 20, () -> false, System::nanoTime);
        try (var guard = new SeedStartupGuard<>(catalog, excluded, word, stock, Map.of(), external, target, amount, b)) {
            while (!guard.step()) {}
            return new Sample(Map.copyOf(guard.lost()), b.searchWork(), b.peakBytes());
        } finally {
            if (b.reservedBytes() != 0) throw new AssertionError("startup leak");
        }
    }

    private static GraphRecipe<Integer> recipe(int i, Random rng, int width) {
        var inputs = new ArrayList<GraphRecipe.Slot<Integer>>();
        var outputs = new LinkedHashMap<Integer, Long>();
        int slots = rng.nextInt(4);
        for (int j = 0; j < slots; j++) {
            int key = rng.nextInt(width);
            long n = 1 + rng.nextInt(3);
            boolean config = rng.nextInt(4) == 0;
            boolean read = config && rng.nextBoolean();
            inputs.add(new GraphRecipe.Slot<>(key, n, j, config, read));
            if (read) outputs.merge(key, n, Long::sum);
        }
        int count = 1 + rng.nextInt(3);
        for (int n = 0; n < count; n++) outputs.merge(rng.nextInt(width), 1L + rng.nextInt(3), Long::sum);
        return new GraphRecipe<>("r" + i, "r" + i, inputs, outputs);
    }

    private static void trial(int seed) {
        var rng = new Random(seed);
        int width = 3 + rng.nextInt(16);
        var rows = new ArrayList<GraphRecipe<Integer>>();
        int size = 1 + rng.nextInt(2 * width);
        for (int i = 0; i < size; i++) rows.add(recipe(i, rng, width));
        Collections.shuffle(rows, rng);
        // An empty priority map cannot remove any registered startup route.
        var compiler = new GraphCompiler<>(rows, Map.of());
        for (int i = 0; i < 6; i++) {
            var word = SequenceSummary.<Integer>empty();
            int firings = 1 + rng.nextInt(4);
            var used = new HashSet<String>();
            int target = -1;
            for (int j = 0; j < firings; j++) {
                var action = rows.get(rng.nextInt(size));
                target = action.executionOutputs().keySet().iterator().next();
                word = word.then(SequenceSummary.recipe(action));
                used.add(action.id());
            }
            var stock = new LinkedHashMap<Integer, Long>();
            word.required().forEach((k, v) -> stock.put(k, v.longValueExact() + rng.nextInt(2)));
            long amount = 1 + rng.nextInt(3);
            var external = i % 3 == 2 ? Set.of(rng.nextInt(width)) : Set.<Integer>of();
            var excluded = new HashSet<String>();
            if (i == 3) {
                String id = rows.get(rng.nextInt(size)).id();
                if (!used.contains(id)) excluded.add(id);
            }
            var reference = check(rows, excluded, word, stock, external, target, amount, 0, LIMIT);
            var cold = check(new GraphCompiler<>(rows).catalog(), excluded, word, stock, external, target, amount, 0, LIMIT);
            var result = check(compiler.catalog(), excluded, word, stock, external, target, amount, LIMIT, cold.work());
            var hot = check(compiler.catalog(), excluded, word, stock, external, target, amount, 0, cold.work());
            for (var r : List.of(cold, result, hot)) {
                if (!r.lost.equals(reference.lost))
                    throw new AssertionError(seed + "/" + i + " " + r + " expected " + reference + " " + rows);
            }
            obligations += reference.lost.size();
            fullWork += reference.work;
            coldWork += cold.work;
            hotWork += hot.work;
            cases++;
        }
    }

    private static void alternate() {
        // Two disjoint pairs have equal aggregate hash and cardinality.
        // One spends the last starter. The other can replace it from raw feed.
        var rows = new ArrayList<GraphRecipe<Integer>>();
        var words = new ArrayList<SequenceSummary<Integer>>();
        for (int i : new int[]{1, 10, 20, 2}) {
            int other = switch (i) { case 1 -> 4; case 2 -> 3; default -> i + 1; };
            rows.add(new GraphRecipe<>("start" + i, "start", List.of(
                    new GraphRecipe.Slot<>(i == 2 ? i : -1, 1)), Map.of(i, i == 2 ? 2L : 1L)));
            rows.add(new GraphRecipe<>("supply" + i, "supply", List.of(
                    new GraphRecipe.Slot<>(-2, 1)), Map.of(other, 1L)));
            var end = new GraphRecipe<>("end" + i, "end", List.of(
                    new GraphRecipe.Slot<>(i, 1), new GraphRecipe.Slot<>(other, 1)), Map.of(0, 1L));
            rows.add(end);
            words.add(SequenceSummary.recipe(end));
        }
        var c = new GraphCompiler<>(rows);
        var cold = new ArrayList<Sample>();
        for (int j : new int[]{0, 1, 2, 1, 0, 2, 3, 0}) {
            var word = words.get(j);
            var stock = new LinkedHashMap<Integer, Long>();
            word.required().forEach((k, v) -> stock.put(k, v.longValueExact()));
            boolean first = j == cold.size();
            if (first) cold.add(check(new GraphCompiler<>(rows).catalog(), Set.of(), word,
                    stock, Set.of(), 0, 1, 0, LIMIT));
            var expected = cold.get(j);
            var got = check(c.catalog(), Set.of(), word, stock, Set.of(), 0, 1, first ? LIMIT : 0, expected.work);
            if (!got.lost.equals(expected.lost) || !got.lost.equals(j == 3 ? Map.of(2, 1L) : Map.of()))
                throw new AssertionError("starter scope " + j + " " + got + " vs " + expected);
            if (!first && j != 0 && got.work >= expected.work)
                throw new AssertionError("disjoint orders lost cached startup information");
        }
        var metrics = c.cacheMetrics().caches().get("startup_index");
        if (metrics.hits() < 3) throw new AssertionError("repeated order rebuilt support " + metrics);
    }

    public static void main(String[] args) {
        alternate();
        int n = args.length < 1 ? 150 : Integer.parseInt(args[0]);
        int start = args.length < 2 ? 0 : Integer.parseInt(args[1]);
        for (int i = start; i < start + n; i++) try {
            trial(i);
        } catch (RuntimeException e) { throw new AssertionError("seed " + i, e); }
        if (obligations == 0) throw new AssertionError("no startup deficits exercised");
        System.out.println("Orders=" + cases + " loans=" + obligations + " full=" + fullWork +
                " cold=" + coldWork + " hot=" + hotWork);
    }
}
