// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;
import java.math.BigInteger;

/** Cross-check positive lot splits against small independent integer boxes. */
public final class RefillAllocationFamilyTest {
    private static void check(boolean yes, String reason) {
        if (!yes) throw new AssertionError(reason);
    }

    private static String raw(int row, int column) { return "raw." + row + "." + column; }
    private static List<GraphRecipe<String>> graph(int n, int[] sizes, int order) {
        var recipes = new ArrayList<GraphRecipe<String>>();
        var finish = new ArrayList<GraphRecipe.Slot<String>>();
        for (int row = 0; row < n; row++) {
            var key = n == 1 ? "product" : "part." + row;
            for (int j = 0; j < sizes.length; j++) {
                String input = raw(row, j);
                recipes.add(new GraphRecipe<>(input, input, List.of(new GraphRecipe.Slot<>(input, 1)),
                        Map.of(key, (long) sizes[j])));
            }
            finish.add(new GraphRecipe.Slot<>(key, 1));
        }
        if (n > 1) recipes.add(new GraphRecipe<>("assemble", "assemble", finish, Map.of("product", 1L)));
        if (order == 1) Collections.reverse(recipes);
        if (order > 1) Collections.shuffle(recipes, new Random(7237 + order));
        return recipes;
    }

    private static void cover(int row, int[] yields, int goal, int j, int[] x, List<Map<String, Long>> accepted) {
        if (j < x.length) {
            for (int i = 0; i <= goal; i++) {
                x[j] = i;
                cover(row, yields, goal, j + 1, x, accepted);
            }
            return;
        }
        int units = 0;
        for (int i = 0; i < x.length; ++i) units += x[i] * yields[i];
        if (units < goal) return;
        var inputs = new HashMap<String, Long>();
        for (int i = 0; i < x.length; i++) if (x[i] > 0) {
            if (units - yields[i] >= goal) return;
            inputs.put(raw(row, i), (long) x[i]);
        }
        accepted.add(inputs);
    }

    private static Set<Map<String, Long>> oracle(int n, int[] sizes, int goal) {
        Set<Map<String, Long>> answers = Set.of(Map.of());
        for (int i = 0; i < n; i++) {
            var splits = new ArrayList<Map<String, Long>>();
            cover(i, sizes, goal, 0, new int[sizes.length], splits);
            var combinations = new HashSet<Map<String, Long>>();
            for (var split : splits) for (var previous : answers) {
                var bill = new HashMap<>(previous);
                bill.putAll(split);
                combinations.add(bill);
            }
            answers = combinations;
        }
        return answers;
    }

    private static GraphPlan<String> solve(int n, int[] sizes, int goal, int order, long work, long bytes, boolean all) {
        var compiler = new GraphCompiler<>(graph(n, sizes, order));
        var budget = new PlanningBudget(0, work, bytes, () -> false, System::nanoTime);
        var job = new GraphPlanner<>(compiler).begin("product", goal, Map.of(), false, true, budget);
        if (all) job.exploreRefillAllocations();
        var answer = PlanRetention.solve(job, budget);
        check(budget.reservedBytes() == 0 && compiler.cacheMetrics().activeSearches() == 0, "workspace leak");
        check(budget.peakBytes() <= bytes && budget.searchWork() <= work + 1, "resource overshoot");
        check(!answer.missingExact().isEmpty(), "Lost all paid material for " + n + " rows at " + work);
        return answer;
    }

    private static Set<Map<String, Long>> replay(GraphPlan<String> p) {
        var actual = new HashSet<Map<String, Long>>();
        var archive = new ArrayList<>(p.alternatives());
        archive.add(p);
        for (var option : archive) {
            check(option.initialExact().equals(option.missingExact()), "invented initial credit");
            PlanVerifier.verify(option.fundedForVerification());
            PlanVerifier.verifyRuntimeInventory(option.fundedForVerification());
            if (option.missing().keySet().stream().allMatch(k -> k.startsWith("raw.")))
                check(actual.add(option.missing()) || !p.alternativesCompared(), "duplicate despite exact comparison");
        }
        return actual;
    }

    // Compare the archive at the two public order boundaries with
    // direct graph search. A proof on a single paid word, or a selected
    // display word, does not authorize dropping other checked choices.
    private static Set<Map<String, Long>> request(int n, int[] sizes, int goal, int order, long work,
                                                  long bytes, boolean capture, boolean pressure) {
        var rules = graph(n, sizes, order);
        var b = new PlanningBudget(0, work, bytes, () -> false, System::nanoTime);
        var job = new RequestPlanningWork<>(capture ? null : new GraphCompiler<>(rules),
                capture ? RefillPeriodsTest.capture(rules) : null, "product", goal, Map.<String, Long>of(), Set.of(),
                null, false, false, "REPORT_MISSING_ITEMS", CatalystPolicy.MINIMAL, true, false, b, () -> false, p -> {});
        var p = PlanRetention.solve(job.exploreRefillAllocations(), b);
        var actual = replay(p);
        check(b.reservedBytes() == 0 && b.peakBytes() <= bytes, "request workspace");
        check(b.searchWork() <= work + 1, "a second debit after the cut");
        check(actual.contains(p.missing()), "lead was not a raw payment");
        check(p.alternativesLimited() == pressure, "unreported eviction");
        check(!job.fallbackMode(), "misattributed archive");
        return actual;
    }

    private static void test(int n, int goal, int... sizes) {
        var expected = oracle(n, sizes, goal);
        for (int k = 0; k < 4; k++) {
            for (boolean capture : new boolean[]{false, true}) {
                var archive = request(n, sizes, goal, k, 1_000_000, 32L << 20, capture, false);
                check(expected.equals(archive), "order handoff n=" + n + " order=" + k + " capture=" + capture);
            }
            var answer = solve(n, sizes, goal, k, 1_000_000, 32L << 20, true);
            var actual = replay(answer);
            check(!answer.alternativesLimited() && answer.alternativesCompared(), "archive flags");
            if (!expected.equals(actual)) {
                var lost = new HashSet<>(expected); lost.removeAll(actual);
                actual.removeAll(expected);
                throw new AssertionError("n=" + n + " goal=" + goal + " order=" + k +
                        " missing=" + lost.stream().limit(2).toList() +
                        " extra=" + actual.stream().limit(2).toList());
            }
        }
    }

    public static void main(String[] args) {
        int[] lots = new int[11];
        Arrays.fill(lots, 1);
        test(1, 1, lots);
        check(replay(solve(1, lots, 1, 1, 100_000, 1L << 20, false)).size() == 11,
                "Single-price proof suppressed other unit sources");
        test(1, 7, 1, 1);
        test(1, 5, 2, 3, 4);
        test(2, 3, 1, 2, 3);
        test(4, 1, 1, 1, 1);
        test(8, 1, 1, 1);

        int[] binary = {1, 1};
        var all = oracle(8, binary, 1);
        for (int work : new int[]{12_000, 25_000, 65_000, 150_000}) {
            var p = solve(8, binary, 1, 2, work, 32L << 20, true);
            var subset = replay(p);
            check(all.contains(p.missing()) && all.containsAll(subset), "handoff at " + work);
        }
        for (boolean capture : new boolean[]{false, true}) {
            var paid = Set.<Map<String, Long>>of();
            for (long cut : new long[]{2_500, 6_000, 12_000, 25_000, 65_000, 150_000}) {
                var now = request(8, binary, 1, 2, cut, 32L << 20, capture, false);
                check(now.containsAll(paid) && all.containsAll(now), "lost a paid prefix at " + cut);
                paid = now;
            }
            check(paid.equals(all), "incomplete independent family");
            var small = request(8, binary, 1, 0, 1_000_000, 512L << 10, capture, true);
            check(all.containsAll(small) && small.size() > binary.length, "memory coverage");
        }
        // Even if the exponential family cannot fit, no independent
        // purchase should disappear from every representative here.
        var ten = oracle(10, binary, 1);
        for (int k = 0; k < 4; k++) {
            var p = solve(10, binary, 1, k, 1_000_000, 1L << 20, true);
            var survivors = replay(p);
            var support = new HashSet<String>();
            for (var bill : survivors) support.addAll(bill.keySet());
            check(ten.containsAll(survivors) && survivors.contains(p.missing()), "invalid representative");
            check(p.alternativesLimited() && survivors.size() < ten.size(), "unchecked eviction");
            for (int i = 0; i < 10; i++)
                check(support.contains(raw(i, 0)) && support.contains(raw(i, 1)), "lost arm " + i + " order " + k);
        }
        var pressure = solve(8, binary, 1, 0, 1_000_000, 512L << 10, true);
        var retained = replay(pressure);
        check(all.contains(pressure.missing()) && all.containsAll(retained) && pressure.alternativesLimited(),
                "memory pressure was not reported");
    }
}
