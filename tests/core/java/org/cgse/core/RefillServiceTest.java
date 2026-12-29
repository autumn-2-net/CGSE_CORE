// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.*;

/** A sibling of the same order can spend work while this continuation is parked. */
public final class RefillServiceTest {
    private static final long GRANT = 120_000;
    private record Trace(long ownWork, Object result) {}

    private static Trace run(PlanningBudget budget, ExecutorService worker, BooleanSupplier advance,
                             Supplier<?> result, boolean preempt) throws Exception {
        long start = budget.nodes(), foreign = 0;
        for (int turn = 0; turn < 10_000; turn++) {
            if (preempt && (turn == 1 || turn == 3 || turn == 5)) {
                budget.charge(500_000);
                foreign += 500_000;
            }
            boolean done = preempt && (turn & 1) != 0 ? worker.submit(advance::getAsBoolean).get(5, TimeUnit.SECONDS) :
                    advance.getAsBoolean();
            if (done) return new Trace(budget.nodes() - start - foreign, result.get());
        }
        throw new AssertionError("no progress");
    }

    private static Trace words(String kind, PlanningBudget b, ExecutorService worker, boolean stop) throws Exception {
        var word = new ArrayList<PlanStep>();
        for (int i = 0; i < 24; i++) {
            for (int j = 0; j < 12; j++) word.add(new PlanStep.Batch("r" + j, j + 1L));
            if (kind.equals("spans")) word.add(new PlanStep.Batch("end" + i, 1));
        }
        switch (kind) {
            case "blocks" -> {
                try (var x = new RefillWordBlocks(word, b, GRANT, true)) {
                    return run(b, worker, x::step, x::result, stop);
                }
            }
            case "anchors" -> {
                try (var x = new RefillWordAnchors(word, b, GRANT)) {
                    return run(b, worker, x::step, x::result, stop);
                }
            }
            case "spans" -> {
                try (var x = new RefillWordSpans(word, b, GRANT)) {
                    return run(b, worker, x::step, x::result, stop);
                }
            }
            case "periods" -> {
                var unit = new PlanStep.Sequence(word);
                try (var x = new RefillUnitPeriods(List.of(unit), unit, b, GRANT)) {
                    return run(b, worker, x::step, x::result, stop);
                }
            }
            case "forms" -> {
                try (var x = new RefillWordNormalForms(RefillWordNormalFormsTest.sample(), b, GRANT)) {
                    return run(b, worker, x::step, x::result, stop);
                }
            }
            case "shapes" -> {
                try (var x = new RefillWordShapes(RefillWordNormalFormsTest.sample(), b, GRANT)) {
                    return run(b, worker, x::step, x::result, stop);
                }
            }
            default -> throw new AssertionError(kind);
        }
    }

    private static GraphRecipe<String> r(String name, Map<String, Long> in, String target, long out) {
        return MissingMaterialExpansionTest.recipe(name, in, Map.of(target, out));
    }

    private static Object checked(GraphPlan<String> plan, Map<String, Long> stock) {
        RefillWordPruningTest.literalVerify(plan, stock, Set.of());
        return List.of(plan.feasible(), plan.missingExact(), plan.patternTimesExact());
    }

    private static Trace refill(String kind, PlanningBudget b, ExecutorService worker, boolean stop) throws Exception {
        // B + 8 feed can pay (return, make)^8, return, finish.
        var inputs = new LinkedHashMap<String, Long>();
        inputs.put("A", 1L);
        inputs.put("feed", 1L);
        var loop = r("make", inputs, "B", 1L);
        var back = r("return", Map.of("B", 1L), "A", 2L);
        var finish = r("finish", Map.of("A", 10L), "G", 1L);
        var stock = Map.of("feed", 8L, "B", 1L);
        var original = RefillWordPruningTest.literalPlan(List.of(back, finish),
                new PlanStep.Sequence(List.of(new PlanStep.Batch("return", 5), new PlanStep.Batch("finish", 1))),
                Map.of(), stock, Set.of());
        var compiler = new GraphCompiler<>(List.of(loop, back, finish));
        try (var order = new RefillProducerOrder<>(compiler, original.missingExact().keySet(), Set.of(), Set.of(), b)) {
            while (!order.step()) {}
            if (kind.equals("supply")) {
                try (var x = new RefillSupplySearch<>(original, order, stock, Set.of(), true, false, b)) {
                    return run(b, worker, x::step, () -> checked(x.result(), stock), stop);
                }
            }
            try (var x = new RefillPlanningSearch<>(compiler, original, order, stock, Set.of(), Set.of(), true, false, b)) {
                return run(b, worker, x::step, () -> checked(x.result(), stock), stop);
            }
        }
    }

    private static Trace paths(String kind, PlanningBudget b, ExecutorService worker, boolean stop) throws Exception {
        var stock = Map.of("R", 1L);
        var old = r("old", Map.of("R", 3L), "G", 1L);
        var cheap = r("new", Map.of("R", 1L), "G", 1L);
        var original = RefillWordPruningTest.literalPlan(List.of(old), new PlanStep.Batch("old", 1),
                Map.of(), stock, Set.of());
        var compiler = new GraphCompiler<>(List.of(old, cheap));
        if (kind.equals("source")) {
            try (var x = new RefillSourceSearch<>(compiler, original, stock, Set.of(), Set.of(), true, false, b)) {
                return run(b, worker, x::step, () -> checked(x.result(), stock), stop);
            }
        }
        if (kind.equals("cover")) {
            try (var x = new SeriesBatchAllocation<>(compiler, "G", 1, stock, Map.of(), Set.of(),
                    true, false, b, System.nanoTime())) {
                return run(b, worker, x::step, () -> x.result() == null ? null : checked(x.result(), stock), stop);
            }
        }
        // Three denominations, an exact cost of 31 R, and no single route can achieve it.
        var list = new ArrayList<GraphRecipe<String>>();
        list.add(r("a", Map.of("R", 6L), "G", 6L));
        list.add(r("b", Map.of("R", 10L), "G", 10L));
        list.add(r("c", Map.of("R", 15L), "G", 15L));
        // Ensure that preprocessing itself spans visits.
        for (int i = 32; i < 101; i++) list.add(r("d" + i, Map.of("R", (long) i), "G", i));
        try (var order = new RefillProducerOrder<>(new GraphCompiler<>(list), List.of("G"), Set.of(), Set.of(), b)) {
            while (!order.step()) {}
            try (var x = RefillBatchMixture.create(order.get("G"), Map.of(), BigInteger.valueOf(31), b)) {
                return run(b, worker, x::step, () -> x.summary() == null ? null :
                        List.of(x.summary().required("R"), x.summary().delta("G")), stop);
            }
        }
    }

    private static Trace sample(String kind, boolean next, ExecutorService worker, boolean preempt) throws Exception {
        var b = new PlanningBudget(0, 4_000_000, 4_000_000, 8192, 64L << 20, () -> false, System::nanoTime, next);
        Trace answer = switch (kind) {
            case "source", "cover", "batch" -> paths(kind, b, worker, preempt);
            case "supply", "planning" -> refill(kind, b, worker, preempt);
            default -> words(kind, b, worker, preempt);
        };
        if (b.reservedBytes() != 0) throw new AssertionError("leaked " + b.reservedBytes());
        return answer;
    }

    public static void main(String[] args) throws Exception {
        var worker = Executors.newSingleThreadExecutor();
        try {
            for (String kind : "anchors spans periods shapes forms blocks supply planning source cover batch".split(" ")) {
                for (boolean next : new boolean[]{true, false}) {
                    var a = sample(kind, next, worker, false);
                    var b = sample(kind, next, worker, true);
                    if (a.result == null || !a.equals(b))
                        throw new AssertionError(kind + " next=" + next + " local work " + a.ownWork + " vs " + b.ownWork);
                    if (kind.equals("batch")) {
                        var exact = BigInteger.valueOf(31);
                        if (!List.of(exact, exact).equals(b.result)) throw new AssertionError("wrong batch cost");
                    } else if (kind.equals("source") || kind.equals("cover") ||
                            kind.equals("supply") || kind.equals("planning") && next) {
                        if (!Boolean.TRUE.equals(((List<?>) b.result).get(0)))
                            throw new AssertionError("lost funded result " + kind);
                    }
                }
            }
        } finally { worker.shutdownNow(); }
    }
}
