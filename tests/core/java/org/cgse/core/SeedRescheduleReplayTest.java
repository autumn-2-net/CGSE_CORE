// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;

/** A serial replacement of a parallel seed loan still needs physical replay. */
public final class SeedRescheduleReplayTest {
    private static GraphRecipe<String> recipe(String id, Map<String,Long> in, Map<String,Long> out) {
        return new GraphRecipe<>(id, id, in.entrySet().stream().sorted(Map.Entry.comparingByKey())
                .map(e -> new GraphRecipe.Slot<>(e.getKey(), e.getValue())).toList(), out);
    }

    private static void run(String mode) {
        var make = recipe("make", Map.of("S", 1L, "raw", 1L), Map.of("mid", 1L));
        var ret = recipe("return", Map.of("mid", 1L), Map.of("S", 1L, "G", 1L));
        var compiler = new GraphCompiler<>(List.of(make, ret));
        var stock = Map.of("S", 1L, "raw", 2L);
        var word = new PlanStep.Sequence(List.of(new PlanStep.Batch("make", 2), new PlanStep.Batch("return", 2)));
        var original = new GraphPlan<>("G", 2, true, word, Map.of("make", make, "return", ret),
                Map.of("S", 2L, "raw", 2L), Map.of("S", 2L), Map.of("S", 1L), GraphPlan.Result.MISSING_SEED, 0, 0);
        PlanVerifier.verify(original.fundedForVerification());
        var replay = new AtomicBoolean();
        boolean stop = mode.equals("cancel");
        var b = new PlanningBudget(0, 1_000_000, () -> {
            if (!replay.get() && Arrays.stream(Thread.currentThread().getStackTrace()).anyMatch(f ->
                    f.getClassName().equals(PlanVerification.class.getName()) && f.getMethodName().equals("step")))
                replay.set(true);
            return stop && replay.get();
        });
        var search = new SeedPortfolio<>(compiler, original, stock, Map.of("S", 1L), Set.of(), Set.of(), true, b);
        boolean cancelled = false;
        try (search) {
            while (!search.step()) {
                if (search.result().feasible()) break;
            }
        } catch (CancellationException expected) {
            if (!stop) throw expected;
            cancelled = true;
        }
        var p = search.result();
        System.out.println(mode + " work=" + b.nodes() + " replayStarted=" + replay + " result=" + p.result());
        if (!mode.equals("control") && (!replay.get() || stop != cancelled))
            throw new AssertionError("publication bypassed replay");
        if (stop) {
            if (p.steps() != original.steps() || !p.missing().equals(original.missing()))
                throw new AssertionError("unverified serial plan escaped");
        } else {
            if (!p.feasible() || !p.initial().equals(stock) || !p.seeds().equals(Map.of("S", 1L)))
                throw new AssertionError("lost funded serial plan");
            PlanVerifier.verify(p);
        }
        if (b.reservedBytes() != 0) throw new AssertionError("leak");
    }

    public static void main(String[] args) {
        for (String mode : args.length == 0 ? new String[]{"control", "replay", "cancel"} : args) run(mode);
    }
}
