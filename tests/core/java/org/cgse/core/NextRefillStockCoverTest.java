// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.TimeUnit;

/** Stock-limited ingredient groups with one material left to purchase. */
public final class NextRefillStockCoverTest {
    private static final long WORK = 60_000_000;

    public static void main(String[] args) throws Exception {
        enumerate();
        try (var scheduler = new PlanningScheduler(1, 2, 4096, 2_000_000)) {
            for (String order : List.of("ABCX", "CABX", "BACX", "BCXA", "XABC", "XCBA"))
                for (var mode : GraphMode.values()) for (boolean intermediate : List.of(false, true)) {
                    boolean spareFirst = order.startsWith("X");
                    for (long raw : new long[]{0, 27, 30}) {
                        var missing = raw == 30 ? Map.<String, Long>of() : spareFirst ?
                                Map.of("spare", raw == 0 ? 6L : 2L) : Map.of("raw", 30 - raw);
                        request(scheduler, order, mode, intermediate, raw, 2, missing);
                    }
                    // With a fixed raw budget, the inverse problem needs
                    // all three raw batches to produce 31 before buying X.
                    for (long spare : new long[]{0, 1}) request(scheduler, order, mode, intermediate, 30, spare,
                            spareFirst ? Map.of("spare", 2 - spare) : Map.of("raw", 10L));
                }
        }
        System.out.println("NextRefillStockCoverTest PASS: 512 independent enumerations, cancellation, 120 requests");
    }

    private static PlanningBudget budget() {
        return new PlanningBudget(0, WORK, WORK, 8192, 64L << 20, () -> false, System::nanoTime);
    }

    private static GraphRecipe<String> recipe(String id, String from, long cost, String to, long output) {
        return new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>(from, cost)), Map.of(to, output));
    }

    private static void request(PlanningScheduler scheduler, String order, GraphMode mode, boolean intermediate,
                                long raw, long spare, Map<String, Long> expected) throws Exception {
        String key = intermediate ? "base" : "G";
        var choices = Map.of('A', recipe("A", "raw", 14, key, 15), 'B', recipe("B", "raw", 10, key, 10),
                'C', recipe("C", "raw", 6, key, 6), 'X', recipe("X", "spare", 2, key, 11));
        var recipes = new ArrayList<GraphRecipe<String>>();
        for (int i = 0; i < order.length(); i++) recipes.add(choices.get(order.charAt(i)));
        if (intermediate) recipes.add(recipe("finish", "base", 42, "G", 1));
        var b = budget();
        var request = new RequestPlanningWork<>(new GraphCompiler<>(recipes), "G", intermediate ? 1 : 42,
                Map.of("raw", raw, "spare", spare), Set.of(), null, false, false, "REPORT_MISSING_ITEMS",
                CatalystPolicy.STOCK, true, false, b, () -> false,
                report -> { throw new AssertionError("Unexpected fallback " + report); }).graphMode(mode);
        try {
            var plan = scheduler.submit(request, b).get(20, TimeUnit.SECONDS);
            // Price units for unrelated inputs are not interchangeable. Preserve the
            // endpoint for this producer order, even if another now leads the UI.
            var choicesSeen = new ArrayList<GraphPlan<String>>();
            choicesSeen.add(plan);
            choicesSeen.addAll(plan.alternatives());
            if (choicesSeen.stream().noneMatch(p -> p.missing().equals(expected)) ||
                    plan.feasible() != expected.isEmpty() || plan.missing().size() != expected.size() ||
                    !expected.isEmpty() && mode == GraphMode.ACYCLIC && !plan.conditionalPreview())
                throw new AssertionError(order + " " + mode + " " + raw + "/" + spare + " got " + plan.missing());

            // Compare the primary against every integral combination with the
            // same purchased resource. At most ceil(42 / yield) batches suffice.
            var price = plan.missing();
            for (long x = 0; x <= 3; x++) for (long y = 0; y <= 5; y++)
                for (long z = 0; z <= 7; z++) for (long t = 0; t <= 4; t++) {
                    if (15*x + 10*y + 6*z + 11*t < 42) continue;
                    long rawGap = Math.max(0L, 14*x + 10*y + 6*z - raw);
                    long spareGap = Math.max(0L, 2*t - spare);
                    if (rawGap <= price.getOrDefault("raw", 0L) && spareGap <= price.getOrDefault("spare", 0L) &&
                            (rawGap < price.getOrDefault("raw", 0L) || spareGap < price.getOrDefault("spare", 0L)))
                        throw new AssertionError("Suboptimal same-material price " + price);
                }
            for (var word : choicesSeen) {
                var times = word.patternTimes();
                long x = times.getOrDefault("A", 0L), y = times.getOrDefault("B", 0L),
                        z = times.getOrDefault("C", 0L), t = times.getOrDefault("X", 0L);
                if (word.missing().keySet().stream().anyMatch(k -> !k.equals("raw") && !k.equals("spare")) ||
                        15*x + 10*y + 6*z + 11*t < 42 || times.getOrDefault("finish", 0L) != (intermediate ? 1 : 0) ||
                        Math.max(0, 14*x + 10*y + 6*z - raw) != word.missing().getOrDefault("raw", 0L) ||
                        Math.max(0, 2*t - spare) != word.missing().getOrDefault("spare", 0L))
                    throw new AssertionError("Wrong funding " + times + " " + word.missing());
                var paid = word.feasible() ? word : word.fundedForVerification();
                PlanVerifier.verify(paid);
                PlanVerifier.verifyRuntimeInventory(paid);
            }
        } finally { request.close(); }
        if (b.reservedBytes() != 0) throw new AssertionError("Request leaked");
    }

    private static void enumerate() {
        var random = new Random(20261213);
        for (int trial = 0; trial < 512; trial++) {
            var recipes = new ArrayList<GraphRecipe<String>>();
            var stock = new HashMap<String, Long>();
            int demand = 1 + random.nextInt(70);
            int remaining = demand;
            for (String key : List.of("spare", "held", "raw")) {
                int n = 1 + random.nextInt(3);
                long capacity = random.nextInt(25);
                stock.put(key, capacity);
                var group = new ArrayList<GraphRecipe<String>>();
                for (int i = 0; i < n; i++) group.add(recipe(key + i, key, 1 + random.nextInt(9), "G", 2 + random.nextInt(10)));
                recipes.addAll(group);
                if (!key.equals("raw")) remaining -= maxOutput(group, key, 0, capacity);
            }
            var raw = recipes.stream().filter(r -> r.inputs().containsKey("raw")).toList();
            long expected = 0;
            while (maxOutput(raw, "raw", 0, expected) < remaining) expected++;
            Collections.shuffle(recipes, random);
            var b = budget();
            try (var order = new RefillProducerOrder<>(new GraphCompiler<>(recipes), List.of("G"), Set.of(), Set.of(), b)) {
                while (!order.step()) {}
                try (var cover = new RefillBatchMixture<>(order.get("G"), Map.of(), BigInteger.valueOf(demand), "raw",
                        key -> BigInteger.valueOf(stock.get(key)), b)) {
                    while (!cover.step()) {}
                    var summary = Objects.requireNonNull(cover.summary());
                    if (!summary.required("raw").equals(BigInteger.valueOf(expected)) ||
                            summary.delta("G").compareTo(BigInteger.valueOf(demand)) < 0)
                        throw new AssertionError("Trial " + trial + " got " + summary.required("raw") + " expected " + expected);
                    for (String key : List.of("spare", "held"))
                        if (summary.required(key).compareTo(BigInteger.valueOf(stock.get(key))) > 0)
                            throw new AssertionError("Stock spent twice on " + key);
                }
                if (trial == 0) try (var cover = new RefillBatchMixture<>(order.get("G"), Map.of(), BigInteger.TEN,
                        "raw", key -> BigInteger.ONE, b)) {
                    if (cover.step()) throw new AssertionError("Expected continuation");
                    b.cancel();
                    try { cover.step(); throw new AssertionError("Ignored cancellation"); }
                    catch (CancellationException expectedCancel) {}
                }
            }
            if (b.reservedBytes() != 0) throw new AssertionError("Cover leaked");
        }
    }

    /** Enumerate all affordable tuples without using a price or residue bound. */
    private static int maxOutput(List<GraphRecipe<String>> group, String key, int at, long stock) {
        if (at == group.size()) return 0;
        var recipe = group.get(at);
        long cost = recipe.inputs().get(key);
        int best = 0;
        for (int i = 0; i <= stock / cost; i++)
            best = Math.max(best, i * recipe.outputs().get("G").intValue() + maxOutput(group, key, at + 1, stock - i*cost));
        return best;
    }
}
