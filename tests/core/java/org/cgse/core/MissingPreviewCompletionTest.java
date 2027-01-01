// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;

/** A bounded refill search must preserve an actual program, not invent production. */
public final class MissingPreviewCompletionTest {
    public static void main(String[] args) {
        retainedPrefixes();
        returnedInputs();
        borrowedTarget();
        mutuallyConsumedSeeds();
        wideCounts();
        historicalNestedCycles();
        noInventedGoal();
        cancellation();
        nativePreview();
        System.out.println("Refill completion: retained prefixes, exact loans, wide counts, native preview and cancellation passed");
    }

    /** Original PreviewProbe depths, migrated from the removed forward mode.
     * The old program printed diagnostics only; now assert finite funding and
     * new production without requiring an optimal cyclic supply boundary. */
    private static void historicalNestedCycles() {
        for (int depth : new int[]{4, 24, 60}) {
            var recipes = new ArrayList<GraphRecipe<String>>();
            for (int i = 0; i < depth; i++) {
                recipes.add(recipe("open" + i, Map.of("C" + i, 1L, "R", 1L), Map.of("C" + (i + 1), 1L)));
                recipes.add(recipe("close" + i, Map.of("C" + (i + 1), 1L, "Q" + (i + 1), 2L), Map.of("C" + i, 1L, "Q" + i, 1L)));
            }
            recipes.add(recipe("inner", Map.of("C" + depth, 1L, "R", 1L), Map.of("C" + depth, 1L, "Q" + depth, 1L)));
            replayNested(depth, recipes, false);
            if (depth == 24) {
                // A fixed slot order in addition to the original Map.of variants.
                var canonical = recipes.stream().map(rule -> recipe(rule.id(),
                        new TreeMap<>(rule.inputs()), new TreeMap<>(rule.outputs()))).toList();
                replayNested(depth, canonical, true);
            }
        }
    }

    private static void replayNested(int depth, List<GraphRecipe<String>> recipes, boolean canonical) {
        var stock = Map.of("C0", 1L, "R", BigInteger.ONE.shiftLeft(depth + 1).subtract(BigInteger.TWO).longValueExact());
        var b = new PlanningBudget(0, 10_000_000, 128L << 20, () -> false, System::nanoTime);
        try (var work = CountPayments.fromRequest(new GraphCompiler<>(recipes), "Q0", 1, stock,
                Set.of(), Map.of(), Set.of(), false, true, b)) {
            while (!OpeningLifecycle.fundedTurn(work, b)) {}
            var plan = Objects.requireNonNull(work.result());
            // An R-only payment needs 2^depth inner firings. Every close
            // decreases sum(i*C_i), initially zero. Hence 2^depth-1
            // closes require at least as many opens, leaving one R due.
            if (canonical) check(plan.missingExact().equals(Map.of("R", BigInteger.ONE)),
                    "Lost a reachable one-unit payment " + plan.missingExact());
            var summary = SequenceSummary.of(plan.steps(), plan.recipes());
            check(summary.delta("Q0").signum() > 0, "Nested refill bought its goal");
            for (var e : plan.initialExact().entrySet()) {
                BigInteger have = PlanningInventory.exactAmount(stock, e.getKey());
                check(e.getValue().subtract(have).max(BigInteger.ZERO).equals(plan.missingExact().getOrDefault(e.getKey(), BigInteger.ZERO)), "Nested funding mismatch");
            }
            PlanVerifier.verify(new GraphPlan<>("Q0", 1, false, plan.steps(), plan.recipes(), plan.initialExact(),
                    plan.seeds(), Map.of(), PlanningStatus.funded(), 0, 0));
        }
        check(b.reservedBytes() == 0, "Nested refill leaked workspace");
    }

    /** The migrated tests exercise the one common backward generator. */
    private static final class Completion implements AutoCloseable {
        final CountPrefix<String> work;
        Completion(Map<String, GraphRecipe<String>> recipes, Map<String, BigInteger> stock,
                   Map<String, BigInteger> goals, PlanningBudget budget) {
            var boundary = new GraphPlan<>("G", goals.get("G").min(ExactAmounts.LONG_MAX).longValueExact(), false,
                    new PlanStep.Sequence(List.of()), Map.of(), goals, Map.of(), goals, PlanningStatus.refill(false), 0, 0);
            work = CountPrefix.fromGoals(new GraphCompiler<>(new ArrayList<>(recipes.values())), boundary,
                    PlanningInventory.exactSnapshot(stock), Set.of(), Set.of(), true, budget);
        }
        boolean step() { return work.step(); }
        PlanStep result() { return work.result() == null ? null : work.result().steps(); }
        @Override public void close() { work.close(); }
    }

    private static void retainedPrefixes() {
        for (int order = 0; order < 8; order++) for (int steps : new int[]{0, 4, 17, 80, 240}) {
            var recipes = new ArrayList<>(List.of(
                    recipe("a", Map.of("raw", 3L, "tool", 1L), Map.of("A", 1L, "tool", 1L)),
                    recipe("b", Map.of("A", 4L), Map.of("B", 1L)),
                    recipe("out", Map.of("B", 3L, "other", 2L), Map.of("G", 1L))));
            Collections.shuffle(recipes, new Random(order));
            Map<String, GraphRecipe<String>> indexed = index(recipes);
            var stock = Map.of("raw", BigInteger.valueOf(300), "tool", BigInteger.ONE);
            var budget = budget();
            var expansion = new Completion(indexed, stock, Map.of("G", BigInteger.valueOf(7)), budget);
            try {
                for (int i = 0; i < steps; i++) if (expansion.step()) break;
                while (!expansion.step()) {}
                var program = Objects.requireNonNull(expansion.result(), "lost prefix after bounded refill");
                checkPrimitive(program, indexed, stock, "G", BigInteger.valueOf(7));
            } finally { expansion.close(); }
            check(budget.reservedBytes() == 0, "retained prefix leaked memory");
        }
    }

    private static void returnedInputs() {
        for (long returned : new long[]{1, 2, 3}) {
            // A partially consumed input needs a prefix loan, not simply total
            // gross input or the final net deficit. A virtual tool is a read arc.
            var recipe = new GraphRecipe<>("r", "r", List.of(new GraphRecipe.Slot<>("A", 3),
                    new GraphRecipe.Slot<>("tool", 1, 1, true, true)), Map.of("A", returned, "tool", 1L, "G", 1L));
            var recipes = index(List.of(recipe));
            var b = budget();
            var expansion = new Completion(recipes, Map.of(), Map.of("G", BigInteger.valueOf(11)), b);
            try {
                while (!expansion.step()) {}
                var program = Objects.requireNonNull(expansion.result());
                var summary = SequenceSummary.of(program, recipes);
                check(summary.required("A").equals(BigInteger.valueOf(3 + (3 - returned) * 10)), "incorrect returned-input loan");
                check(summary.required("tool").equals(BigInteger.ONE), "virtual tool multiplied by runs");
                checkPrimitive(program, recipes, Map.of(), "G", BigInteger.valueOf(11));
            } finally { expansion.close(); }
            check(b.reservedBytes() == 0, "return completion leaked");
        }
    }

    private static void borrowedTarget() {
        var recipes = index(List.of(recipe("borrow", Map.of("G", 1L), Map.of("G", 1L, "A", 1L)),
                recipe("finish", Map.of("A", 3L), Map.of("G", 1L))));
        for (long existing : new long[]{0, 3}) for (int steps = 0; steps < 25; steps++) {
            var stock = Map.of("G", BigInteger.valueOf(existing));
            var b = budget();
            var e = new Completion(recipes, stock, Map.of("G", BigInteger.valueOf(existing + 7)), b);
            try {
                for (int i = 0; i < steps; i++) if (e.step()) break;
                while (!e.step()) {}
                var program = Objects.requireNonNull(e.result());
                var held = new HashMap<>(stock);
                var missing = new HashMap<String, BigInteger>();
                fire(program, recipes, held, missing);
                check(held.getOrDefault("G", BigInteger.ZERO).subtract(missing.getOrDefault("G", BigInteger.ZERO))
                        .compareTo(BigInteger.valueOf(existing + 7)) >= 0, "borrowed target seed replaced production: stock=" + stock + "; held=" + held + "; missing=" + missing + "; word=" + e.result());
                var funded = new HashMap<>(stock);
                missing.forEach((k,v) -> funded.merge(k,v,BigInteger::add));
                var extra = new HashMap<String, BigInteger>();
                fire(program, recipes, funded, extra);
                check(extra.isEmpty(), "target seed refill was not sufficient");
            } finally { e.close(); }
            check(b.reservedBytes() == 0, "borrowed target completion leaked");
        }
    }

    private static void mutuallyConsumedSeeds() {
        for (int size : new int[]{8, 33}) for (int order : new int[]{0, 7}) {
            mutuallyConsumedSeeds(size, order, 1L);
        }
        mutuallyConsumedSeeds(8, 7, 1000L);
    }

    private static void mutuallyConsumedSeeds(int size, int order, long scale) {
        var recipes = new ArrayList<GraphRecipe<String>>();
        var seeds = new LinkedHashMap<String, Long>();
        for (int i = 0; i < size; i++) {
            int next = (i + 1) % size;
            long unit = i == 0 ? scale : 1L;
            recipes.add(recipe("r" + i, Map.of("s" + next, next == 0 ? 2 * scale : 2L),
                    Map.of("s" + i, unit)));
            seeds.put("s" + i, unit);
        }
        recipes.add(recipe("finish", Map.of("s0", scale), Map.of("G", 1L)));
        Collections.shuffle(recipes, new Random(order));
        var b = new PlanningBudget(0, 4_000_000, 64L << 20, () -> false, System::nanoTime);
        var work = new GraphPlanningWork<>(new GraphCompiler<>(recipes), "G", 43, Map.of(), Set.of(), seeds, true, true, b);
        try {
            while (!work.step()) {}
            var plan = work.result();
            check(!plan.status().executable() && !plan.missingExact().isEmpty(), "mutually consumed seeds lost refill");
            // Buying 46 s0 lots and three of every other even key
            // lets every odd producer run once before the 43 deliveries.
            // Consolidating the bill onto another key must not hide a
            // larger peak loan. Changing one material's unit is immaterial.
            plan.missingExact().forEach((key, gap) -> check(gap.compareTo(
                    BigInteger.valueOf(46L * seeds.get(key))) <= 0, "Lossy loan " + key + "=" + gap));
            var held = new HashMap<>(plan.missingExact());
            var extra = new HashMap<String, BigInteger>();
            fire(plan.steps(), index(recipes), held, extra);
            check(extra.isEmpty() && held.getOrDefault("G", BigInteger.ZERO).compareTo(BigInteger.valueOf(43)) >= 0,
                    "seed refill did not fund target");
            seeds.forEach((k,v) -> check(held.getOrDefault(k, BigInteger.ZERO).compareTo(BigInteger.valueOf(v)) >= 0,
                    "refill failed to preserve seed " + k));
        } finally { work.close(); }
        check(b.reservedBytes() == 0, "seed completion leaked");
    }

    private static void wideCounts() {
        var recipes = index(List.of(recipe("r", Map.of("A", 3L), Map.of("A", 1L, "G", 1L))));
        BigInteger count = BigInteger.valueOf(Long.MAX_VALUE).add(BigInteger.valueOf(13));
        var b = budget();
        var expansion = new Completion(recipes, Map.of(), Map.of("G", count), b);
        try {
            while (!expansion.step()) {}
            var summary = SequenceSummary.of(expansion.result(), recipes);
            check(summary.delta("G").equals(count), "wide output count truncated");
            check(summary.required("A").equals(count.multiply(BigInteger.TWO).add(BigInteger.ONE)), "wide loan truncated");
            check(b.nodes() < 20_000, "wide refill expanded primitive runs");
        } finally { expansion.close(); }
        check(b.reservedBytes() == 0, "wide completion leaked");
    }

    private static void noInventedGoal() {
        for (var recipes : List.of(Map.<String, GraphRecipe<String>>of(),
                index(List.of(recipe("turnover", Map.of("G", 1L), Map.of("G", 1L)))))) {
            var b = budget();
            var e = new Completion(recipes, Map.of(), Map.of("G", BigInteger.ONE), b);
            try {
                while (!e.step()) {}
                check(SequenceSummary.of(e.result(), recipes).delta("G").signum() == 0, "requested output was invented");
            } finally { e.close(); }
            check(b.reservedBytes() == 0, "failed completion leaked");
        }
        var b = budget();
        var ordinary = new DemandExpansion<>(Map.of(), Map.of(), Map.of("G", BigInteger.ONE), b);
        try {
            while (!ordinary.step()) {}
            check(ordinary.result() == null, "ordinary search borrowed hypothetical stock");
        } finally { ordinary.close(); }
    }

    private static void cancellation() {
        for (int stop = 0; stop < 12; stop++) {
            var cancelled = new AtomicBoolean();
            var b = new PlanningBudget(0, 100_000, 16L << 20, cancelled::get, System::nanoTime);
            var rs = index(List.of(recipe("a", Map.of("raw", 1L), Map.of("A", 1L)),
                    recipe("g", Map.of("A", 100L), Map.of("G", 1L))));
            var e = new Completion(rs, Map.of("raw", BigInteger.TEN), Map.of("G", BigInteger.TEN), b);
            try {
                for (int i = 0; i < stop; i++) if (e.step()) break;
                cancelled.set(true);
                try { e.step(); throw new AssertionError("cancel ignored"); }
                catch (java.util.concurrent.CancellationException expected) { /* Completion obeys the same cancellation. */ }
            } finally { e.close(); }
            check(b.reservedBytes() == 0, "cancelled summary/prefix leaked");
        }
    }

    private static void nativePreview() {
        for (int size : new int[]{8, 97, 320}) {
            var recipes = new ArrayList<GraphRecipe<String>>();
            for (int i = 0; i < size; i++) recipes.add(recipe("r" + i,
                    Map.of("s" + i, 2L, "s" + ((i + 1) % size), 1L, "raw", 1L), Map.of("s" + i, 3L)));
            recipes.add(recipe("finish", Map.of("s0", 1L), Map.of("G", 1L)));
            // Sum(s_i) never grows and starts at zero. The order is impossible,
            // but a borrowed seed has an independently executable refill plan.
            var b = new PlanningBudget(0, 4_000_000, 64L << 20, () -> false, System::nanoTime);
            var compiler = new GraphCompiler<>(recipes);
            var work = new GraphPlanningWork<>(compiler, "G", 3, Map.of("raw", 99L), true, true, b);
            try {
                while (!work.step()) {}
                var plan = work.result();
                check(!plan.status().executable() && !plan.missingExact().isEmpty(), "native missing preview unavailable: " + size + " " + plan.status());
                checkPrimitive(plan.steps(), index(recipes), Map.of("raw", BigInteger.valueOf(99)), "G", BigInteger.valueOf(3));
                var initial = PlanVerifier.initialExact(plan.steps(), plan.recipes(), "G", 3, plan.seeds());
                initial.forEach((k,v) -> check(v.compareTo(BigInteger.valueOf(k.equals("raw") ? 99 : 0).add(plan.missingExact().getOrDefault(k, BigInteger.ZERO))) <= 0, "refill did not fund original recipe"));
            } finally { work.close(); }
            check(b.reservedBytes() == 0, "native preview leaked");
        }
    }

    private static void checkPrimitive(PlanStep step, Map<String, GraphRecipe<String>> recipes,
                                       Map<String, BigInteger> stock, String target, BigInteger amount) {
        var held = new HashMap<>(stock);
        var missing = new HashMap<String, BigInteger>();
        fire(step, recipes, held, missing);
        check(held.getOrDefault(target, BigInteger.ZERO).compareTo(amount) >= 0, "primitive replay missed output");
        // Replay again with every initial deficit supplied before the first step.
        var funded = new HashMap<>(stock);
        missing.forEach((k,v) -> funded.merge(k, v, BigInteger::add));
        var extra = new HashMap<String, BigInteger>();
        fire(step, recipes, funded, extra);
        check(extra.isEmpty(), "loan was not an executable initial refill");
        check(!missing.containsKey(target), "primitive replay fabricated requested output");
    }

    private static void fire(PlanStep step, Map<String, GraphRecipe<String>> recipes, Map<String, BigInteger> held, Map<String, BigInteger> missing) {
        if (step instanceof PlanStep.Sequence s) { for (var child : s.children()) fire(child, recipes, held, missing); return; }
        if (step instanceof PlanStep.Repeat r) { check(r.times() < 10000, "unbounded test replay"); for (int i=0; i<r.times(); i++) fire(r.body(), recipes, held, missing); return; }
        var batch = (PlanStep.Batch) step;
        check(batch.runs() < 10000, "unbounded test batch");
        var recipe = recipes.get(batch.recipe());
        for (int i=0; i<batch.runs(); i++) {
            for (var input : recipe.inputs().entrySet()) {
                BigInteger have=held.getOrDefault(input.getKey(), BigInteger.ZERO), need=BigInteger.valueOf(input.getValue());
                if (have.compareTo(need)<0) { missing.merge(input.getKey(), need.subtract(have), BigInteger::add); have=need; }
                held.put(input.getKey(), have.subtract(need));
            }
            recipe.outputs().forEach((k,v) -> held.merge(k, BigInteger.valueOf(v), BigInteger::add));
        }
    }

    private static Map<String, GraphRecipe<String>> index(List<GraphRecipe<String>> recipes) {
        var result = new LinkedHashMap<String, GraphRecipe<String>>();
        recipes.forEach(r -> result.put(r.id(), r));
        return result;
    }
    private static GraphRecipe<String> recipe(String id, Map<String, Long> in, Map<String, Long> out) {
        return new GraphRecipe<>(id, id, in.entrySet().stream().map(e -> new GraphRecipe.Slot<>(e.getKey(), e.getValue())).toList(), out);
    }
    private static PlanningBudget budget() { return new PlanningBudget(0, 2_000_000, 32L << 20, () -> false, System::nanoTime); }
    private static void check(boolean value, String message) { if (!value) throw new AssertionError(message); }
}
