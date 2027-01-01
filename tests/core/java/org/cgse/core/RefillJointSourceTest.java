// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/** Interior coproduct mixtures, checked against primitive words and exact conservation. */
public final class RefillJointSourceTest {
    private static int checks;
    private static void check(boolean c, String detail) { checks++; if (!c) throw new AssertionError(detail); }
    private static GraphRecipe<String> r(String id, Map<String, Long> in, Map<String, Long> out) {
        return MissingMaterialExpansionTest.recipe(id, in, out);
    }
    private static PlanningBudget budget() { return MissingMaterialExpansionTest.budget(4_000_000); }
    private static List<GraphRecipe<String>> routes(long quantity, boolean tool) {
        var x = new LinkedHashMap<>(Map.of("X", 1L)); var y = new LinkedHashMap<>(Map.of("Y", 1L));
        var a = new LinkedHashMap<>(Map.of("A", 3L, "B", 1L)); var b = new LinkedHashMap<>(Map.of("A", 1L, "B", 3L));
        if (tool) { x.put("tool", 1L); y.put("tool", 1L); a.put("tool", 1L); b.put("tool", 1L); }
        return new ArrayList<>(List.of(r("makeX", Map.of("raw", 1L), Map.of("X", 1L)),
                r("makeY", Map.of("raw", 1L), Map.of("Y", 1L)), r("useX", x, a), r("useY", y, b),
                r("finish", Map.of("A", 4 * quantity, "B", 4 * quantity), Map.of("G", 1L))));
    }
    private static GraphPlan<String> solve(List<GraphRecipe<String>> recipes, Map<String, Long> stock, String entry) {
        var compiler = new GraphCompiler<>(recipes); var b = budget(); GraphPlan<String> answer;
        if (entry.equals("main")) answer = new GraphPlanner<>(compiler).plan("G", 1, stock, false, true, b);
        else if (entry.equals("fallback")) answer = GraphPlanner.plan(GraphMode.ACYCLIC, compiler, "G", 1, stock, Set.of(), Map.of(), false, true, b);
        else {
            var finish = recipes.stream().filter(r -> r.id().equals("finish")).findFirst().orElseThrow();
            try (var work = new CountPayments<>(compiler, MissingMaterialExpansionTest.partial(finish, stock),
                    stock, Set.of(), Set.of(), true, false, b)) {
                while (!work.step()) {}
                answer = work.result();
            }
        }
        check(b.reservedBytes() == 0, "Entry workspace " + entry);
        RefillWordPruningTest.literalVerify(answer, stock, Set.of());
        return answer;
    }
    public static void main(String[] args) throws Exception {
        projectedRows(2, 8193, 1L << 20, true);
        projectedRows(192, 3, 1L << 20, true);
        projectedRows(192, 3, 2048, false);
        sharedPrices(); entries(); exactCorners(); scopes(); largeCounts(); scheduler();
        var recipes = routes(1, false);
        OpeningLifecycle.sources(recipes, old(recipes));
        System.out.println("RefillJointSourceTest: assertions=" + checks);
    }
    private static void entries() {
        for (long quantity : new long[]{1, 3, 17}) for (int order = 0; order < 3; order++)
            for (boolean tool : List.of(false, true)) for (String entry : List.of("expand", "fallback", "main")) {
                var recipes = routes(quantity, tool);
                if (order == 1) Collections.reverse(recipes);
                if (order == 2) Collections.shuffle(recipes, new Random(20261020));
                var stock = tool ? Map.of("tool", 1L, "raw", 1L) : Map.<String, Long>of();
                var answer = solve(recipes, stock, entry);
                if (tool && entry.equals("fallback")) {
                    check(answer.status().model() == PlanningStatus.Model.RESTRICTED &&
                            answer.missing().equals(Map.of("A", 4 * quantity, "B", 4 * quantity)) &&
                            !answer.patternTimes().containsKey("useX") && !answer.patternTimes().containsKey("useY"),
                            "ACYCLIC restored physical returned-tool sources");
                    // The identical input/order retains the original optimal
                    // mixture oracle in both FULL and full refill entries.
                    continue;
                }
                long raw = 2 * quantity - (tool ? 1 : 0);
                check(answer.missing().equals(Map.of("raw", raw)), "Mixture " + quantity + "/" + order + "/" + tool + "/" + entry + ": " + answer.missing());
                if (tool) check(answer.initial().get("tool") == 1L, "Multiplied shared startup entity");
                // Each source creates four total A+B. The target consumes
                // eight per unit, so 2q is a lower bound attained by q of each.
                var witness = new PlanStep.Sequence(List.of(new PlanStep.Batch("makeX", quantity), new PlanStep.Batch("makeY", quantity),
                        new PlanStep.Batch("useX", quantity), new PlanStep.Batch("useY", quantity), new PlanStep.Batch("finish", 1)));
                var independentlyFunded = RefillWordPruningTest.literalPlan(recipes, witness, Map.of(), stock, Set.of());
                RefillWordPruningTest.literalVerify(independentlyFunded, stock, Set.of());
                check(independentlyFunded.missing().equals(answer.missing()), "Conservation witness mismatch");
            }
        var direct = List.of(r("x", Map.of("raw", 1L), Map.of("A", 3L, "B", 1L)),
                r("y", Map.of("raw", 1L), Map.of("A", 1L, "B", 3L)),
                r("finish", Map.of("A", 4L, "B", 4L), Map.of("G", 1L)));
        for (String entry : List.of("expand", "fallback", "main")) {
            check(solve(direct, Map.of(), entry).missing().equals(Map.of("raw", 2L)), "One-hop joint sources " + entry);
            var answer = solve(routes(1, true), Map.of(), entry);
            check(answer.missing().equals(entry.equals("fallback") ? Map.of("A", 4L, "B", 4L) :
                    Map.of("raw", 2L, "tool", 1L)), "Returned-tool domain bill " + entry);
            if (entry.equals("fallback")) check(answer.status().model() == PlanningStatus.Model.RESTRICTED &&
                    !answer.patternTimes().containsKey("useX") && !answer.patternTimes().containsKey("useY"),
                    "Restricted returned-tool source became executable");
        }
    }
    // Summing a left and a right row forces x + y >= 2q.
    // Equality then requires x = y = q, independently of scale,
    // duplicated co-products, and the order of physical bindings.
    private static void projectedRows(int width, int shift, long memory, boolean fits) {
        var first = new LinkedHashMap<String, Long>();
        var second = new LinkedHashMap<String, Long>();
        for (int i = 0; i < width; i++) {
            first.put("p" + i, i % 2 == 0 ? 3L : 1L);
            second.put("p" + i, i % 2 == 0 ? 1L : 3L);
        }
        var a = r("a", Map.of("x", 1L), first);
        var b = r("b", Map.of("y", 1L), second);
        var q = BigInteger.ONE.shiftLeft(shift).add(BigInteger.ONE);
        var need = q.shiftLeft(2);
        for (var sources : List.of(List.of(a, b), List.of(b, a))) {
            var pair = new RefillPairCounts.Choice<>("p0", sources.get(0), sources.get(1));
            var budget = new PlanningBudget(0, 1_000_000, memory, () -> false, System::nanoTime);
            try (var cover = new RefillPairCounts<>(pair, key -> need, budget)) {
                while (!cover.step()) { }
                var fold = cover.summary();
                if (!fits) {
                    check(fold == null && cover.word() == null, "Unfunded corner");
                } else {
                    check(fold != null && fold.required("x").equals(q) && fold.required("y").equals(q),
                            "Missed exact joint quantity");
                    for (String key : first.keySet())
                        check(fold.delta(key).equals(need), "Lost a physical co-product " + key);
                }
            }
            check(budget.reservedBytes() == 0 && budget.peakBytes() <= memory, "Pair storage ownership");
        }
    }
    private static void exactCorners() {
        // Enumerated small integer reference: the heuristic may miss an optimum,
        // but every emitted pair must obey all original rows and prefix funding.
        var random = new Random(20261020); int emitted = 0;
        for (int n = 0; n < 192; n++) {
            long a = 1 + random.nextInt(7), b = 1 + random.nextInt(7), c = 1 + random.nextInt(7), d = 1 + random.nextInt(7);
            long e = 1 + random.nextInt(7), f = 1 + random.nextInt(7);
            long u = 1 + random.nextInt(31), v = 1 + random.nextInt(31), w = 1 + random.nextInt(31);
            var first = r("first", Map.of("x", 1L), Map.of("A", a, "B", b, "C", e));
            var second = r("second", Map.of("y", 1L), Map.of("A", c, "B", d, "C", f));
            var needs = Map.of("A", BigInteger.valueOf(u), "B", BigInteger.valueOf(v), "C", BigInteger.valueOf(w)); var budget = budget();
            try (var work = new RefillPairCounts<>(new RefillPairCounts.Choice<>("A", first, second), k -> needs.getOrDefault(k, BigInteger.ZERO), budget)) {
                while (!work.step()) {}
                if (work.summary() == null) continue;
                emitted++;
                var word = (PlanStep.Sequence) work.word();
                long x = ((PlanStep.Batch) word.children().get(0)).runs(), y = ((PlanStep.Batch) word.children().get(1)).runs();
                check(x > 0 && y > 0 && a * x + c * y >= u && b * x + d * y >= v && e * x + f * y >= w, "Invalid rounded corner");
                long oracle = Long.MAX_VALUE;
                for (long i = 1; i <= 32; i++) for (long j = 1; j <= 32; j++)
                    if (a * i + c * j >= u && b * i + d * j >= v && e * i + f * j >= w) oracle = Math.min(oracle, i + j);
                check(x + y >= oracle, "Improvement below exhaustive optimum");
                var plan = RefillWordPruningTest.literalPlan(List.of(first, second, r("finish", Map.of("A", u, "B", v, "C", w), Map.of("G", 1L))),
                        new PlanStep.Sequence(List.of(work.word(), new PlanStep.Batch("finish", 1))), Map.of(), Map.of(), Set.of());
                RefillWordPruningTest.literalVerify(plan, Map.of(), Set.of());
            }
            check(budget.reservedBytes() == 0, "Corner workspace");
        }
        check(emitted == 192, "Unexpected corner admission loss");
    }
    private static GraphPlan<String> old(List<GraphRecipe<String>> recipes) {
        return RefillWordPruningTest.literalPlan(recipes, new PlanStep.Sequence(List.of(
                new PlanStep.Batch("makeX", 2), new PlanStep.Batch("makeY", 1),
                new PlanStep.Batch("useX", 2), new PlanStep.Batch("useY", 1), new PlanStep.Batch("finish", 1))),
                Map.of(), Map.of(), Set.of());
    }
    private static GraphPlan<String> refine(List<GraphRecipe<String>> recipes, GraphPlan<String> old, Set<String> excluded, Set<String> external, PlanningBudget budget) {
        GraphPlan<String> result;
        try (var work = new CountSourceMoves<>(new GraphCompiler<>(recipes), old, Map.of(), external, excluded, true, false, budget, null)) {
            while (!work.step()) {}
            result = work.result();
        }
        check(budget.reservedBytes() == 0, "Joint owner leak");
        return result;
    }
    // Every lot must produce its own part. Changing the common
    // byproduct never saves raw material, except when a part is in
    // stock already. In that case an empty raw row must not suppress
    // the alternative that uses the held intermediate.
    private static long commonOutputs(int n, boolean held, boolean reverse) {
        var craft = new LinkedHashMap<String, Long>();
        craft.put("common", 1L);
        var stock = new LinkedHashMap<String, Long>();
        var routes = new ArrayList<GraphRecipe<String>>();
        var prior = new ArrayList<PlanStep>();
        for (int i = 0; i < n; i++) {
            String part = "part" + i;
            String raw = "raw" + i;
            var input = Map.of(raw, 1L);
            routes.add(r("left" + i, input, Map.of(part, 1L, "common", 1L)));
            routes.add(r("right" + i, input, Map.of(part, 1L, "other", 1L)));
            prior.add(new PlanStep.Batch("left" + i, 1));
            craft.put(part, 1L);
            if (i > 0) stock.put(raw, 1L);
        }
        if (held) stock.put("part0", 1L);
        routes.add(r("finish", craft, Map.of("G", 1L)));
        prior.add(new PlanStep.Batch("finish", 1));
        if (reverse) Collections.reverse(routes);
        var original = RefillWordPruningTest.literalPlan(routes, new PlanStep.Sequence(prior), Map.of(), stock, Set.of());
        var b = budget();
        try (var moves = new CountSourceMoves<>(new GraphCompiler<>(routes), original, stock, Set.of(),
                Set.of(), true, false, b, null)) {
            while (!moves.step()) { }
            var best = moves.result();
            check(best.status().executable() == held, "Lost the stocked part");
            if (!held) check(best.missing().equals(Map.of("raw0", 1L)), "Changed a forced terminal purchase");
            RefillWordPruningTest.literalVerify(best, stock, Set.of());
        }
        check(b.reservedBytes() == 0, "Common-output search leak");
        return b.searchWork();
    }
    private static void sharedPrices() {
        for (boolean reverse : new boolean[]{false, true}) {
            commonOutputs(16, true, reverse);
            // Doubling a tight family should take less than quadratic
            // work. An unindexed pair fan-out repeats the entire word.
            long small = commonOutputs(16, false, reverse), large = commonOutputs(32, false, reverse);
            check(large < 4 * small, "Repeated common-output fan-out " + small + " -> " + large);
        }
    }
    private static void scopes() {
        var recipes = routes(1, false); var original = old(recipes);
        check(refine(recipes, original, Set.of("useY"), Set.of(), budget()) == original, "Excluded producer");
        var altered = new ArrayList<>(recipes); altered.set(3, r("useY", Map.of("foreign", 1L), Map.of("A", 1L, "B", 3L)));
        check(refine(altered, original, Set.of(), Set.of(), budget()) == original, "Rebound physical ID");
        var seeded = new GraphPlan<>("G", 1, false, original.steps(), original.recipes(), Map.of("raw", 5L),
                Map.of("raw", 2L), Map.of("raw", 5L), PlanningStatus.refill(false), 0, 0);
        var answer = refine(recipes, seeded, Set.of(), Set.of(), budget());
        check(answer.missing().equals(Map.of("raw", 4L)) && answer.seeds().equals(seeded.seeds()), "Consumed final seed");
        RefillWordPruningTest.literalVerify(answer, Map.of(), Set.of());
        var conditional = GraphPlan.ownedRefill(original, original.steps(), original.recipes(), original.initialExact(),
                original.missingExact(), PlanningStatus.refill(false).in(PlanningStatus.Model.INCOMPLETE), 0);
        answer = refine(recipes, conditional, Set.of(), Set.of(), budget());
        check(answer.status().conditionalPreview() && answer.seedOptimality() == null, "Invented full coverage or optimality");
        var bindings = new LinkedHashMap<>(original.recipes());
        bindings.put("late", new GraphRecipe<>("late", "late", List.of(new GraphRecipe.Slot<>("tool", 1, 0, true, false)), Map.of("Z", 1L)));
        var sensitive = GraphPlan.ownedRefill(original, original.steps(), bindings, original.initialExact(), original.missingExact(), original.status(), 0);
        check(refine(recipes, sensitive, Set.of(), Set.of(), budget()) == sensitive, "Changed per-push contract");
        // A cheap mixture consumes one raw type of each; summing unlike inputs
        // would falsely dominate the original homogeneous missing vector.
        altered = new ArrayList<>(recipes); altered.set(1, r("makeY", Map.of("other", 1L), Map.of("Y", 1L)));
        var homogeneous = RefillWordPruningTest.literalPlan(altered, new PlanStep.Sequence(List.of(new PlanStep.Batch("makeX", 4),
                new PlanStep.Batch("useX", 4), new PlanStep.Batch("finish", 1))), Map.of(), Map.of(), Set.of());
        check(refine(altered, homogeneous, Set.of(), Set.of(), budget()) == homogeneous, "Summed incomparable bills");
        // Lossy cyclic cross-consumption is deliberately declined by this arm.
        var budget = budget();
        try (var work = new RefillPairCounts<>(new RefillPairCounts.Choice<>("A",
                r("x", Map.of("B", 2L), Map.of("A", 3L)), r("y", Map.of("A", 2L), Map.of("B", 3L))),
                k -> BigInteger.valueOf(4), budget)) {
            while (!work.step()) {}
            check(work.summary() == null, "Signed corner rounding admitted");
        }
        check(budget.reservedBytes() == 0, "Signed-row workspace");
    }
    private static void largeCounts() {
        var recipes = routes(1, false); BigInteger q = BigInteger.ONE.shiftLeft(80).add(BigInteger.valueOf(13));
        var word = new PlanStep.Sequence(List.of(PlanStep.batch("makeX", q.multiply(BigInteger.TWO)), PlanStep.batch("makeY", q),
                PlanStep.batch("useX", q.multiply(BigInteger.TWO)), PlanStep.batch("useY", q), PlanStep.batch("finish", q)));
        var bindings = new LinkedHashMap<String, GraphRecipe<String>>(); for (var recipe : recipes) bindings.put(recipe.id(), recipe);
        var old = new GraphPlan<>("G", 1, false, word, bindings, Map.of("raw", q.multiply(BigInteger.valueOf(3))),
                Map.of(), Map.of("raw", q.multiply(BigInteger.valueOf(3))), PlanningStatus.refill(false), 0, 0);
        var answer = refine(recipes, old, Set.of(), Set.of(), budget());
        // The original enormous word is retained as input evidence, but only
        // one output is requested and there is no final reserve for its surplus.
        check(answer.missingExact().equals(Map.of("raw", BigInteger.TWO)), "Unrequested old surplus became mandatory");
        var counts = answer.patternTimesExact();
        for (var r : recipes) check(counts.get(r.id()).equals(BigInteger.ONE), "Unrequested old count retained " + r.id());
        PlanVerifier.verify(GraphPlan.ownedRefill(answer, answer.steps(), answer.recipes(), answer.initialExact(), Map.of(), PlanningStatus.funded(), 0));
        // A real long-sized order with doubled recipe inputs requires each
        // balanced branch to execute 2*MAX batches. Four units of A+B per
        // branch batch independently bound raw below by 4*MAX, attained here.
        recipes = routes(2, false);
        BigInteger amount = BigInteger.valueOf(Long.MAX_VALUE), branch = amount.multiply(BigInteger.TWO);
        word = new PlanStep.Sequence(List.of(PlanStep.batch("makeX", branch.multiply(BigInteger.TWO)), PlanStep.batch("makeY", branch),
                PlanStep.batch("useX", branch.multiply(BigInteger.TWO)), PlanStep.batch("useY", branch), PlanStep.batch("finish", amount)));
        bindings = new LinkedHashMap<>(); for (var recipe : recipes) bindings.put(recipe.id(), recipe);
        old = new GraphPlan<>("G", Long.MAX_VALUE, false, word, bindings, Map.of("raw", branch.multiply(BigInteger.valueOf(3))),
                Map.of(), Map.of("raw", branch.multiply(BigInteger.valueOf(3))), PlanningStatus.refill(false), 0, 0);
        answer = refine(recipes, old, Set.of(), Set.of(), budget());
        check(answer.missingExact().equals(Map.of("raw", amount.multiply(BigInteger.valueOf(4)))), "Actual large mixture demand narrowed");
        counts = answer.patternTimesExact();
        for (var recipe : recipes) check(counts.get(recipe.id()).equals(recipe.id().equals("finish") ? amount : branch),
                "Actual required BigInteger count narrowed: " + recipe.id());
        PlanVerifier.verify(GraphPlan.ownedRefill(answer, answer.steps(), answer.recipes(), answer.initialExact(), Map.of(), PlanningStatus.funded(), 0));
    }
    private static void scheduler() throws Exception {
        var recipes = routes(17, false); var b = budget();
        try (var scheduler = new PlanningScheduler(1, 8, 64, 1_000_000_000)) {
            var compiler = new GraphCompiler<>(recipes);
            var future = scheduler.submit(new PlanningScheduler.Work<GraphPlan<String>>() {
                final GraphPlanningWork<String> work = new GraphPlanningWork<>(compiler, "G", 1, Map.of(), false, true, b);
                public boolean advance(PlanningScheduler.Slice slice) {
                    while (slice.nextUncharged()) if (work.step()) return true;
                    return false;
                }
                public GraphPlan<String> result() { return work.result(); }
                public void close() { work.close(); }
            }, b);
            var answer = future.get(20, TimeUnit.SECONDS);
            check(answer.missing().equals(Map.of("raw", 34L)), "Scheduled joint sources");
            RefillWordPruningTest.literalVerify(answer, Map.of(), Set.of());
        }
        check(b.reservedBytes() == 0, "Scheduled owner workspace");
    }
}
