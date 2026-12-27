// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.TimeUnit;

/** Same-input groups in the common backward expansion and both public request domains. */
public final class NextRefillBatchMixtureTest {
    private static final long WORK = 60_000_000, MEMORY = 64L << 20;

    public static void main(String[] args) throws Exception {
        oracle();
        wideAndInterrupted();
        sparseGroups();
        try (var scheduler = new PlanningScheduler(1, 2, 4096, 2_000_000)) {
            for (String order : List.of("ABC", "ACB", "BAC", "BCA", "CAB", "CBA"))
                for (var mode : GraphMode.values()) for (boolean intermediate : List.of(false, true)) {
                    request(scheduler, order, mode, intermediate, 1, 0);
                    request(scheduler, order, mode, intermediate, 1, 30);
                    request(scheduler, order, mode, intermediate, 1_000_000_000_000L, 0);
                    request(scheduler, order, mode, intermediate, 1_000_000_000_000L, 14_000_000_000_016L);
                }
        }
        System.out.println("NextRefillBatchMixtureTest PASS: 512 enumerations, guards, wide counts and 96 requests");
    }

    private static PlanningBudget budget() {
        return new PlanningBudget(0, WORK, WORK, 8192, MEMORY, () -> false, System::nanoTime, true);
    }

    private static GraphRecipe<String> recipe(String id, String from, long input, String to, long output) {
        return new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>(from, input)), Map.of(to, output));
    }

    private static List<GraphRecipe<String>> sources(String to, long costScale, long outputScale) {
        return List.of(recipe("A", "raw", 14 * costScale, to, 15 * outputScale),
                recipe("B", "raw", 10 * costScale, to, 10 * outputScale),
                recipe("C", "raw", 6 * costScale, to, 6 * outputScale));
    }

    private static void request(PlanningScheduler scheduler, String order, GraphMode mode,
                                boolean intermediate, long bulk, long held) throws Exception {
        // For 15q+16 demand, q A + B + C costs 14q+16. At most q A
        // forces that lower bound, q+1 A still needs another batch.
        long demand = 15 * bulk + 16, raw = 14 * bulk + 16;
        var sources = sources(intermediate ? "base" : "G", 1, 1);
        var recipes = new ArrayList<GraphRecipe<String>>();
        for (int i = 0; i < order.length(); i++) recipes.add(sources.get(order.charAt(i) - 'A'));
        if (intermediate) recipes.add(recipe("finish", "base", demand, "G", 1));
        var b = budget();
        Map<String, Long> stock = held == 0 ? Map.of() : Map.of("raw", held);
        var request = new RequestPlanningWork<>(new GraphCompiler<>(recipes), "G", intermediate ? 1 : demand,
                stock, Set.of(), null, false, false, "REPORT_MISSING_ITEMS", CatalystPolicy.STOCK, true, false,
                b, () -> false, report -> { throw new AssertionError("Unexpected fallback " + report); }).graphMode(mode);
        try {
            var plan = scheduler.submit(request, b).get(20, TimeUnit.SECONDS);
            if (held == raw ? !plan.feasible() : !plan.missing().equals(Map.of("raw", raw - held)) ||
                    !(mode == GraphMode.FULL ? plan.result() == GraphPlan.Result.MISSING_INPUT : plan.conditionalPreview()))
                throw new AssertionError(order + " " + mode + " " + plan.result() + " " + plan.missing());
            var times = plan.patternTimes();
            if (times.getOrDefault("A", 0L) != bulk || times.getOrDefault("B", 0L) != 1 ||
                    times.getOrDefault("C", 0L) != 1 || times.getOrDefault("finish", 0L) != (intermediate ? 1 : 0))
                throw new AssertionError("Unexpected mixture " + times);
            var funded = new GraphPlan<>("G", plan.amount(), false, plan.steps(), plan.recipes(), plan.initialExact(),
                    plan.seeds(), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
            PlanVerifier.verify(funded);
            PlanVerifier.verifyRuntimeInventory(funded);
        } finally { request.close(); }
        if (b.reservedBytes() != 0) throw new AssertionError("Request leaked");
    }

    private static void oracle() {
        var random = new Random(20261213);
        for (int trial = 0; trial < 512; trial++) {
            var sources = new ArrayList<GraphRecipe<String>>();
            int n = 3 + random.nextInt(3);
            for (int i = 0; i < n; i++) {
                int output = 4 + random.nextInt(24);
                int cost = trial % 3 == 0 ? output : 1 + random.nextInt(29);
                sources.add(recipe("r" + i, "raw", cost, "G", output));
            }
            int demand = 1 + random.nextInt(80);
            long expected = enumerate(sources, 0, demand);
            expand(sources, demand, Set.of(), expected);
        }
        // D wins the relaxed residue with 46 output. Negative anchor
        // counts are illegal, so the finite-demand retry must find A+B+C.
        var sources = new ArrayList<>(sources("G", 1, 1));
        sources.add(recipe("D", "raw", 43, "G", 46));
        expand(sources, 31, Set.of(), 30);
        expand(sources, 31, Set.of("C"), 34);
    }

    /** Independent enumeration of every bounded tuple of counts. */
    private static long enumerate(List<GraphRecipe<String>> sources, int at, long demand) {
        if (demand <= 0) return 0;
        if (at == sources.size()) return Long.MAX_VALUE;
        var source = sources.get(at);
        long cost = source.inputs().get("raw"), output = source.outputs().get("G");
        long best = Long.MAX_VALUE;
        for (long i = 0; i <= (demand + output - 1) / output; i++) {
            long rest = enumerate(sources, at + 1, demand - i * output);
            if (rest != Long.MAX_VALUE) best = Math.min(best, cost * i + rest);
        }
        return best;
    }

    private static void expand(List<GraphRecipe<String>> sources, int demand, Set<String> excluded, long expected) {
        var b = budget();
        try (var expansion = MissingMaterialExpansion.fromRequest(new GraphCompiler<>(sources), "G", demand,
                Map.of("raw", 1L), Set.of(), Map.of("raw", 1L), excluded, false, true, b)) {
            while (!expansion.step()) {}
            var plan = expansion.result();
            if (!plan.missing().equals(Map.of("raw", expected)) || !Collections.disjoint(plan.patternTimes().keySet(), excluded))
                throw new AssertionError("Demand " + demand + " expected " + expected + " got " + plan.missing());
        }
        if (b.reservedBytes() != 0) throw new AssertionError("Expansion leaked");
    }

    private static void wideAndInterrupted() {
        long input = Long.MAX_VALUE / 14, output = Long.MAX_VALUE / 15;
        var compiler = new GraphCompiler<>(sources("G", input, output));
        var bulk = BigInteger.ONE.shiftLeft(100);
        var demand = bulk.multiply(BigInteger.valueOf(15)).add(BigInteger.valueOf(16))
                .multiply(BigInteger.valueOf(output)).subtract(BigInteger.ONE);
        var raw = bulk.multiply(BigInteger.valueOf(14)).add(BigInteger.valueOf(16)).multiply(BigInteger.valueOf(input));
        var owner = budget();
        try (var order = new RefillProducerOrder<>(compiler, List.of("G"), Set.of(), Set.of(), owner)) {
            while (!order.step()) {}
            for (String test : List.of("wide", "memory", "cancel", "binding")) {
                var b = budget();
                long reserved = test.equals("memory") ? MEMORY - 128 : 0;
                b.reserve(reserved);
                Map<String, GraphRecipe<String>> bound = test.equals("binding") ?
                        Map.of("B", recipe("B", "other", 1, "G", 1)) : Map.of();
                try (var cover = RefillBatchMixture.create(order.get("G"), bound, demand, b)) {
                    if (test.equals("cancel")) {
                        if (cover.step()) throw new AssertionError("Expected a continuation");
                        b.cancel();
                        try { cover.step(); throw new AssertionError("Ignored cancellation"); }
                        catch (CancellationException expected) {}
                    } else while (!cover.step()) {}
                    if (test.equals("wide")) {
                        if (!raw.equals(cover.summary().required("raw")) || cover.summary().delta("G").compareTo(demand) < 0)
                            throw new AssertionError("Wide cover");
                    } else if (cover.summary() != null) throw new AssertionError("Unexpected cover on " + test);
                }
                b.release(reserved);
                if (b.reservedBytes() != 0) throw new AssertionError(test + " leaked");
            }
        }
        if (owner.reservedBytes() != 0) throw new AssertionError("Order leaked");
    }

    private static void sparseGroups() {
        var many = new ArrayList<GraphRecipe<String>>();
        for (int i = 0; i < 64; i++) many.add(recipe("extra" + i, "raw", 100 + i, "G", 1));
        many.addAll(sources("G", 1, 1));
        expand(many, 31, Set.of(), 30);

        // A+B+C attains ceil(demand * (m-1) / m). Only a few residues
        // need to be visited even though the modulus exceeds Integer.MAX_VALUE.
        long m = 4_000_000_019L;
        var sparse = List.of(recipe("A", "raw", m - 1, "G", m), recipe("B", "raw", 10, "G", 10),
                recipe("C", "raw", 6, "G", 6));
        checkGroup(sparse, m + 16, m + 15, false);

        // A and B alone can attain the unit-rate lower bound with
        // 1500 A + 8501 B. This case visits thousands of tied residues.
        var tied = List.of(recipe("A", "raw", 10007, "G", 10007), recipe("B", "raw", 10008, "G", 10008),
                recipe("C", "raw", 20019, "G", 20019));
        checkGroup(tied, 10001L * 10007 + 8501, 10001L * 10007 + 8501, true);
    }

    private static void checkGroup(List<GraphRecipe<String>> recipes, long demand, long expected, boolean large) {
        var owner = budget();
        try (var order = new RefillProducerOrder<>(new GraphCompiler<>(recipes), List.of("G"), Set.of(), Set.of(), owner)) {
            while (!order.step()) {}
            for (boolean tight : List.of(false, true)) {
                var b = budget();
                if (tight) b.charge(WORK - 512);
                try (var cover = RefillBatchMixture.create(order.get("G"), Map.of(), BigInteger.valueOf(demand), b)) {
                    long before;
                    do {
                        before = b.nodes();
                        if (cover.step()) break;
                        if (b.nodes() - before > 64) throw new AssertionError("Oversized slice");
                    } while (true);
                    if (large && tight) {
                        if (cover.summary() != null || b.remainingWork() < 448) throw new AssertionError("Stole ordinary work");
                    } else if (!BigInteger.valueOf(expected).equals(cover.summary().required("raw")) ||
                            cover.summary().delta("G").compareTo(BigInteger.valueOf(demand)) < 0)
                        throw new AssertionError("Sparse cover " + demand);
                    if (large && !tight && b.nodes() <= 8192) throw new AssertionError("Long search was not exercised");
                    if (!large && b.peakBytes() > 64L << 10) throw new AssertionError("Dense residue table");
                }
                if (b.reservedBytes() != 0) throw new AssertionError("Sparse cover leaked");
            }
        }
        if (owner.reservedBytes() != 0) throw new AssertionError("Sparse order leaked");
    }
}
