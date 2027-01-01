// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/** Verified stock rebasing and refill sub-searches keep a funded winner on later stops. */
public final class RefillChainRetentionTest {
    private static GraphRecipe<String> recipe(String id, Map<String, Long> in, Map<String, Long> out) {
        return new GraphRecipe<>(id, id, in.entrySet().stream().map(e -> new GraphRecipe.Slot<>(e.getKey(), e.getValue())).toList(), out);
    }

    private static GraphPlan<String> missing(GraphRecipe<String> rule, Map<String, Long> bill) {
        var p = new GraphPlan<>("T", 1, false, new PlanStep.Batch(rule.id(), 1), Map.of(rule.id(), rule),
                rule.inputs(), Map.of(), bill, PlanningStatus.refill(false), 0, 0);
        PlanVerifier.verify(p.fundedForVerification());
        return p;
    }

    private static long normalize(String mode, long bytes) {
        var rule = recipe("make", Map.of("T", 1L, "X", 1L), Map.of("T", 2L));
        boolean gap = mode.equals("gap");
        var before = missing(rule, gap ? rule.inputs() : Map.of("T", 1L));
        before.markNetProductionVerified();
        var other = missing(recipe("alt", Map.of("Y", 1L), Map.of("T", 1L)), Map.of("Y", 1L));
        boolean options = mode.equals("options");
        if (options) before = before.withAlternatives(List.of(other));
        var stock = gap ? Map.of("T", 1L) : rule.inputs();
        var b = new PlanningBudget(0, 65536, bytes, () -> false, System::nanoTime);
        var compiler = new GraphCompiler<>(List.of(rule, other.recipes().get("alt")));
        try (var rebasing = NormalizedArchiveTest.open(compiler, before, stock, Set.of(), b)) {
            try {
                while (rebasing.busy()) rebasing.step();
            } catch (PlanningBudget.Exhausted limit) {
                if (limit.limit() != PlanningStatus.Stop.MEMORY_LIMIT) throw limit;
            }
            var actual = rebasing.result();
            System.out.println(mode + " bytes=" + b.reservedBytes() + " observed=" + (actual == null ? "-" : actual.status()));
            if (mode.equals("short")) {
                if (actual != null) throw new AssertionError("partially rebased bill escaped");
            } else {
                if (actual == null || actual.steps() != before.steps() || actual.status().executable() == gap ||
                        !actual.missing().equals(gap ? Map.of("X", 1L) : Map.of()) || !actual.alternatives().isEmpty())
                    throw new AssertionError("lost completed stock correction or unrebased option escaped");
                PlanVerifier.verify(actual.fundedForVerification());
            }
        }
        if (b.reservedBytes() != 0) throw new AssertionError("normalization memory");
        return b.peakBytes();
    }

    private static void source(String mode) {
        var old = recipe("old", Map.of("Y", 1L), Map.of("T", 1L));
        var next = recipe("free", Map.of("X", 1L), Map.of("T", 1L));
        var compiler = new GraphCompiler<>(List.of(old, next));
        var start = missing(old, old.inputs());
        var b = budget();
        try (var work = new CountSourceMoves<>(compiler, start, next.inputs(), Set.of(), Set.of(), true, false, b, null)) {
            funded(mode, b, work::step, work::result);
        }
        if (b.reservedBytes() != 0) throw new AssertionError("source memory");
    }

    private static PlanningBudget budget() {
        return new PlanningBudget(0, 1_000_000, 64L << 20, () -> false, System::nanoTime);
    }

    private static void boundary(String mode) {
        var old = recipe("finish", Map.of("C", 1L), Map.of("A", 1L, "T", 1L));
        var a = recipe("split", Map.of("A", 1L, "ore", 1L), Map.of("A", 1L, "B", 1L));
        var c = recipe("join", Map.of("B", 1L), Map.of("C", 1L));
        var catalog = new GraphCompiler<>(List.of(a, c, old));
        var start = missing(old, old.inputs());
        var b = budget();
        try (var work = new CountPayments<>(catalog, start, a.inputs(), Set.of(), Set.of(), true, false, b)) {
            funded(mode, b, work::step, work::result);
        }
        if (b.reservedBytes() != 0) throw new AssertionError("boundary memory");
    }

    private static void reschedule(String mode) {
        var original = recipe("excess", Map.of("A", 1L, "R", 2L), Map.of("A", 1L, "T", 1L));
        var direct = recipe("free", Map.of("A", 1L, "X", 1L), Map.of("A", 1L, "T", 1L));
        var rules = new LinkedHashMap<String, GraphRecipe<String>>();
        rules.put(direct.id(), direct);
        rules.put(original.id(), original);
        var start = new GraphPlan<>("T", 1, true, new PlanStep.Batch(original.id(), 1), rules,
                original.inputs(), Map.of("A", 1L), Map.of("R", 2L), PlanningStatus.refill(false), 0, 0);
        PlanVerifier.verify(start.fundedForVerification());
        var b = budget();
        try (var work = RefillReschedulingTest.reopen(new GraphCompiler<>(List.copyOf(rules.values())), start, direct.inputs(), Set.of(), b)) {
            funded(mode, b, work::step, work::result);
        }
        if (b.reservedBytes() != 0) throw new AssertionError("rescheduling memory");
    }

    private static void funded(String mode, PlanningBudget b, BooleanSupplier step, Supplier<GraphPlan<String>> result) {
        boolean done;
        do {
            done = step.getAsBoolean();
        } while (!done && (result.get() == null || !result.get().status().executable()));
        var paid = result.get();
        if (paid == null || !paid.status().executable() || !paid.missingExact().isEmpty())
            throw new AssertionError("lost funded recovery " + mode);
        b.cancel();
        if (!done) {
            try { step.getAsBoolean(); throw new AssertionError("ignored cancellation"); }
            catch (CancellationException expected) { }
        }
        var retained = result.get();
        if (retained == null || !retained.status().executable() || !retained.missingExact().isEmpty())
            throw new AssertionError("lost retained recovery " + mode);
        PlanVerifier.verify(retained);
    }

    public static void main(String[] args) {
        long main = normalize("control", 65536);
        normalize("short", main - 1);
        normalize("main", main);
        normalize("gap", 65536);
        normalize("options", main);
        source("source");
        boundary("boundary");
        reschedule("reschedule");
    }
}
