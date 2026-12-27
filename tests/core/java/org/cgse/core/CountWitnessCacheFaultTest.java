// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletionException;
import java.util.function.LongSupplier;

/** Fail the optional witness memoization after full verification and nowhere else. */
public final class CountWitnessCacheFaultTest {
    private static final class ErrorMarker extends Error {}
    private static final class Clock implements LongSupplier {
        final String mode;
        boolean fired;
        Clock(String mode) { this.mode = mode; }
        @Override public long getAsLong() {
            if (!fired) for (var e : Thread.currentThread().getStackTrace()) {
                if (!e.getClassName().equals(CountScheduleContinuations.class.getName()) ||
                        !e.getMethodName().equals("rememberWithinBudget")) continue;
                fired = true;
                switch (mode) {
                    case "fault" -> throw new IllegalStateException("clock unavailable for optional cache");
                    case "cancel" -> throw new CompletionException(new CancellationException());
                    case "fatal" -> throw new CompletionException(new ErrorMarker());
                    case "timeout" -> { return 2_000_001L; }
                }
            }
            return 1L;
        }
    }

    public static void main(String[] args) {
        for (String mode : args.length == 0 ? new String[]{"fault", "timeout", "cancel", "fatal", "control"} : args)
            run(mode);
    }

    private static void run(String mode) {
        var make = new GraphRecipe<>("make", "make", List.of(new GraphRecipe.Slot<>("raw", 1)), Map.of("part", 1L));
        var compiler = new GraphCompiler<>(List.of(make));
        var clock = new Clock(mode);
        var b = new PlanningBudget(1, 1_000_000, 1_000_000, 0, 64L << 20, () -> false, clock, true);
        b.start();
        Map<String, Long> stock=Map.of("raw", 1L);
        try (var model = RecipeCountModel.create(compiler, "part", 1, stock, Map.of(), Set.of(), Set.of(), true, b);
             var execution = CountExecution.deferred(model, b);
             var branch = new IntegerCountBranch<>(model, execution, "part", 1, stock, Map.of(), Set.of(),
                     false, true, b, 1L, List.of())) {
            branch.scheduledCandidate(new CountSchedule<>(model, new BigInteger[]{BigInteger.ONE}, b).retainWitnessForAssembly());
            Throwable hard = null;
            try { branch.run(8192, List.of(), List.of(), List.of(), null, () -> false); }
            catch (CompletionException wrapped) { hard = wrapped.getCause(); }
            catch (ErrorMarker | CancellationException termination) { hard = termination; }
            System.out.println(mode + " state=" + branch.state + " fired=" + clock.fired + " hard=" + hard +
                    " work=" + b.nodes() + " " + b.diagnostics());
            if (!clock.fired || branch.verifying == null || branch.verifying.summary() == null)
                throw new AssertionError("Failed to reach verified witness cache");
            if (hard instanceof CancellationException != mode.equals("cancel") ||
                    hard instanceof ErrorMarker != mode.equals("fatal")) throw new AssertionError("Swallowed cancellation or fatal failure");
            if (hard == null) {
                if (branch.state!=IntegerCountBranch.State.FOUND || !branch.plan.feasible())
                    throw new AssertionError("Optional reuse lost the checked witness");
                PlanVerifier.verify(branch.plan);
            }
        }
        if (b.reservedBytes()!=0) throw new AssertionError("Leak "+b.reservedBytes());
    }
}
