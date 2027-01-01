// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;

/** Repeated DAGs share only completed ports. A request can hand its own
 * execution summary to verification, with fresh funding and target checks. */
public final class DemandHandoffTest {
    public static void main(String[] args) {
        resumeAcrossOrders();
        insideOneRecipe();
        refuseOnce();
        interruptedPreparation();
        immutableFold();
        batchCounts();
        alternate();
        System.out.println("Demand program continuation, identity and fresh physical checks passed");
    }

    private static GraphRecipe<String> rule(String id, String output, String... inputs) {
        return new GraphRecipe<>(id, id, Arrays.stream(inputs)
                .map(k -> new GraphRecipe.Slot<>(k, 1L)).toList(), Map.of(output, 1L));
    }

    private static PlanningBudget budget(long cache, long memory) {
        return new PlanningBudget(0, 4_000_000, 4_000_000, cache, memory, () -> false, System::nanoTime);
    }

    private static PlanningBudget budget() { return budget(8192, 128L << 20); }

    private static void resumeAcrossOrders() {
        int n = 3109;
        var recipes = new ArrayList<GraphRecipe<String>>();
        for (int i = 1; i <= n; i++)
            recipes.add(rule("p" + i, "k" + i, "k" + (i - 1), "A", "B", "C"));
        var compiler = new GraphCompiler<>(recipes);
        var target = "k" + n;
        var graph = compiler.compile(target, Map.of(), Set.of(), budget());
        var cold = budget();
        check(compiler.demandProgram(graph, cold) == null && cold.cachePreparationWork() == 0, "first sight");
        var next = budget();
        check(compiler.demandProgram(graph, next) == null && next.cachePreparationWork() > 0, "partial publication");
        long used = next.cachePreparationWork();
        var refused = budget(0, 1);
        check(compiler.demandProgram(graph, refused) == null, "quota refusal");
        var last = budget();
        var program = compiler.demandProgram(graph, last);
        check(program != null && last.cachePreparationWork() < used, "restarted preparation");
        check(compiler.demandProgram(graph, refused) == program && refused.cachePreparationWork() == 0, "hot path");
        for (int missing = 0; missing <= 2; missing++) {
            long units = 2L + missing, total = n * units;
            var stock = Map.of("k0", units - Math.min(1, missing), "A", total - (missing == 2 ? 2L : 0L),
                    "B", total, "C", total);
            var b = budget(8192, 2304L << 10);
            var work = new GraphPlanningWork<>(compiler, target, units, stock, false, true, b);
            try {
                while (!work.step()) {}
                var plan = work.result();
                check(plan.status().executable() == (missing == 0), "wrong status");
                check(plan.missing().equals(switch (missing) {
                    case 0 -> Map.of();
                    case 1 -> Map.of("k0", 1L);
                    default -> Map.of("k0", 1L, "A", 2L);
                }), "stale quantity or stock");
                var counts = plan.knownPatternTimes();
                check(counts != null && counts.size() == n && counts.equals(PlanCountComputation.of(plan.steps())),
                        "cached plan counts differ from the physical word");
                var funded = plan.fundedForVerification();
                PlanVerifier.verify(funded);
                PlanVerifier.verifyRuntimeInventory(funded);
            } finally { work.close(); }
            check(b.reservedBytes() == 0, "reservation leaked");
        }
    }

    private static void insideOneRecipe() {
        var inputs = new String[129];
        Arrays.setAll(inputs, i -> "in" + i);
        var compiler = new GraphCompiler<>(List.of(rule("all", "T", inputs)));
        var graph = compiler.compile("T", Map.of(), Set.of(), budget());
        GraphDemandProgram<String> program = null;
        for (int request = 0; request < inputs.length && program == null; request++) {
            var b = budget(2, 1);
            program = compiler.demandProgram(graph, b);
            check(b.nodes() == 0 && b.cachePreparationWork() <= 2, "wrong account");
        }
        check(program != null, "wide recipe made no progress");
        var stock = new HashMap<String, Long>();
        for (String input : inputs) stock.put(input, 1L);
        try (var s = new GraphSolve<>(graph, "T", 1, stock, Set.of(), Map.of(), false, true, budget(),
                System.nanoTime(), CatalystPolicy.MINIMAL, stock).program(program)) {
            while (!s.step()) {}
            check(s.result().initial().equals(stock), "missing port");
            PlanVerifier.verify(s.result());
        }
    }

    private static void interruptedPreparation() {
        var keys = new String[200];
        Arrays.setAll(keys, i -> "key" + i);
        var compiler = new GraphCompiler<>(List.of(rule("r", "T", keys)));
        var normal = budget();
        var graph = compiler.compile("T", Map.of(), Set.of(), normal);
        compiler.demandProgram(graph, normal);
        var first = budget(60, 1);
        check(compiler.demandProgram(graph, first) == null, "premature publication");

        // Re-enter with a second order while the first one owns the cursor.
        var peer = budget();
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        var stopped = new PlanningBudget(0, 1000, 1000, 1000, 1, () -> {
            int n = calls.incrementAndGet();
            if (n == 1) check(compiler.demandProgram(graph, peer) == null, "incomplete cursor escaped");
            return n >= 5;
        }, System::nanoTime);
        try {
            compiler.demandProgram(graph, stopped);
            throw new AssertionError("cancelled preparation completed");
        } catch (java.util.concurrent.CancellationException expected) {
            check(peer.cachePreparationWork() == 0, "two owners prepared the same region");
        }
        // 201 ports at half a work unit each. Less than a fresh preparation
        // remains, but enough to finish the already started one.
        var next = budget(60, 1);
        var done = compiler.demandProgram(graph, next);
        check(done != null && done.region(0).inputs() == keys.length, "cancellation reset other orders");
        check(compiler.demandProgram(graph, peer) == done && peer.cachePreparationWork() == 0, "hot order rebuilt");
    }

    private static void refuseOnce() {
        var inputs = new String[34_000];
        Arrays.setAll(inputs, i -> "k" + i);
        var recipe = rule("large", "T", inputs);
        var compiler = new GraphCompiler<>(List.of(recipe));
        var graph = new GraphCompiler.Compiled<>(Map.of("large", recipe), Map.of("T", recipe),
                List.of(new GraphCompiler.Region<>(List.of(recipe), false)));
        compiler.demandProgram(graph, budget());
        check(compiler.demandProgram(graph, budget()) == null, "structural limit");
        var b = budget();
        check(compiler.demandProgram(graph, b) == null && b.cachePreparationWork() == 0, "repeated refusal");
    }

    private static void batchCounts() {
        var recipes = Map.of("a", rule("a", "x", "raw"), "b", rule("b", "T", "x"),
                "loop", rule("loop", "x", "x"));
        var a = new PlanStep.Batch("a", 2);
        var b = new PlanStep.Batch("b", 3);
        var wide = PlanStep.batch("a", java.math.BigInteger.valueOf(Long.MAX_VALUE).add(java.math.BigInteger.ONE));
        var wider = PlanStep.batch("a", java.math.BigInteger.valueOf(Long.MAX_VALUE).shiftLeft(1).add(java.math.BigInteger.ONE));
        var flat = new PlanStep.Sequence(List.of(a, b, a, wide, wider, new PlanStep.Repeat(b, 8)));
        try (var fold = new SummaryComputation<>(flat, recipes, budget(), true)) {
            while (!fold.step()) {}
            var counts = fold.batchCounts();
            check(counts != null && counts.equals(PlanCountComputation.of(flat)) &&
                    counts.get("a").equals(java.math.BigInteger.valueOf(Long.MAX_VALUE)
                            .multiply(java.math.BigInteger.valueOf(3)).add(java.math.BigInteger.valueOf(6))) &&
                    counts.get("b").intValueExact() == 27 &&
                    List.copyOf(counts.keySet()).equals(List.of("a", "b")), "span counts or registration order");
        }
        for (var nested : List.of(new PlanStep.Repeat(flat, 4), new PlanStep.Batch("loop", 1),
                new PlanStep.Repeat(a, 0))) {
            var root = new PlanStep.Sequence(List.of(b, nested, b));
            try (var fold = new SummaryComputation<>(root, recipes, budget(), true)) {
                while (!fold.step()) {}
                check(fold.batchCounts() == null, "partial counts leaked from nested or returned batches");
            }
        }
    }

    private static void immutableFold() {
        var compiler = new GraphCompiler<>(List.of(rule("r", "T", "X")));
        var graph = compiler.compile("T", Map.of(), Set.of(), budget());
        var b = budget();
        var stock = Map.of("X", 2L);
        try (var s = new GraphSolve<>(graph, "T", 2, stock, Set.of(), Map.of(), false, true, b,
                System.nanoTime(), CatalystPolicy.MINIMAL, stock)) {
            while (!s.step()) {}
            var plan = s.result();
            var fold = s.retainAssembly();
            check(fold != null && plan.knownPatternTimes() != null, "assembly work lost");
            try (var verification = fold.verify(plan, b)) {
                while (!verification.step()) {}
                check(verification.checkedFold(plan) == fold.summary(), "recomputed the same word");
            }
            try {
                var underfunded = GraphPlan.ownedRefill(plan, plan.steps(), plan.recipes(), Map.of(),
                        Map.of(), PlanningStatus.funded(), 0);
                reject(fold, underfunded, b);
                var rebound = GraphPlan.ownedRefill(plan, plan.steps(), Map.of("r", rule("r", "T", "Y")),
                        plan.initialExact(), Map.of(), PlanningStatus.funded(), 0);
                reject(fold, rebound, b);
                var fewer = GraphPlan.ownedRefill(plan, PlanStep.batch("r", java.math.BigInteger.ONE),
                        plan.recipes(), plan.initialExact(), Map.of(), PlanningStatus.funded(), 0);
                reject(fold, fewer, b);
            } finally { b.release(fold.bytes()); }
        }
        check(b.reservedBytes() == 0, "leaked fold");
    }

    private static void reject(PlanVerification.Fold<String> fold, GraphPlan<String> plan, PlanningBudget b) {
        try (var verification = fold.verify(plan, b)) {
            while (!verification.step()) {}
            throw new AssertionError("invalid funding, word or binding accepted");
        } catch (IllegalArgumentException expected) {
            check(expected.getMessage().startsWith("Unfunded prefix:"), "unexpected failure");
        }
    }

    private static void alternate() {
        var c = new GraphCompiler<>(List.of(rule("bad", "T", "X"), rule("good", "T", "Y")));
        var b = budget();
        var work = new GraphPlanningWork<>(c, "T", 5, Map.of("Y", 5L), false, true, b);
        try {
            while (!work.step()) {}
            check(work.result().status().executable(), "first source's bill hid an alternative");
            PlanVerifier.verify(work.result());
        } finally { work.close(); }
    }

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
}
