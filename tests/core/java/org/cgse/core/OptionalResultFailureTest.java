// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;
import java.util.concurrent.*;
import java.util.function.LongSupplier;

/** A failed diagnostic clock must not erase a verified order. Solver/cancellation faults stay observable. */
public final class OptionalResultFailureTest {
    private static final class Clock implements LongSupplier {
        final String trigger;
        int hits;

        Clock(String mode) { trigger = mode; }

        public long getAsLong() {
            String site = switch (trigger) {
                case "time", "missing", "proof", "cancel" -> "RequestPlanningWork.recordFirst";
                case "retry" -> "RequestPlanningWork.releaseFallbackWork";
                case "validation" -> "PlanningBudget$CandidateObservation.finish";
                case "cache" -> "GraphPlan.prepareExecutionGraph";
                default -> "PlanningBudget.start";
            };
            for (var frame : Thread.currentThread().getStackTrace()) {
                if (!(frame.getClassName() + "." + frame.getMethodName()).endsWith("." + site)) continue;
                hits++;
                if (trigger.equals("cancel")) throw new CancellationException("request cancelled");
                throw new IllegalStateException("clock unavailable during " + site);
            }
            return 0;
        }
    }

    private static void trial(String mode) throws Exception {
        var clock = new Clock(mode);
        var memory = new PlanningMemory(4L << 20);
        var account = new PlanningBudget(40, 320000, 320000, 8192, 4L << 20, () -> false, clock, true).memory(memory);
        var recipe = new GraphRecipe<>("P", "P", List.of(new GraphRecipe.Slot<>("I", 1)), Map.of("T", 1L));
        boolean missing = mode.equals("missing"), proof = mode.equals("proof"), retry = mode.equals("retry");
        var c = new GraphCompiler<>(List.of(recipe));
        var work = new RequestPlanningWork<>(c, "T", 3, Map.of("I", missing || proof ? 2L : 3L),
                Set.of(), null, false, false, "test", CatalystPolicy.MINIMAL, retry, false, account,
                () -> false, r -> {});
        if (proof) {
            // Get a real, unrestricted stock contradiction without subsequently
            // constructing a missing-input preview for this test.
            var slot = RequestPlanningWork.class.getDeclaredField("current");
            slot.setAccessible(true);
            slot.set(work, new GraphPlanningWork<>(c, "T", 3, Map.of("I", 2L), false, true, account)
                    .missingPreview(false));
        }
        try (var scheduler = new PlanningScheduler(1, 1, 10, 1_000_000L)) {
            try {
                var answer = retry ? work.limited(new PlanningBudget.Exhausted(PlanningBudget.Limit.SEARCH_LIMIT)) :
                        scheduler.submit(work, account).get(10, TimeUnit.SECONDS);
                if (proof || mode.equals("early") || mode.equals("cancel")) throw new AssertionError("spurious plan");
                if (answer.feasible() == missing || !answer.missingExact().equals(missing ?
                        Map.of("I", java.math.BigInteger.ONE) : Map.of())) throw new AssertionError("changed result");
                PlanVerifier.verify(answer.fundedForVerification());
                if (work.attempts().primary() == null || retry && work.attempts().fallback() == null)
                    throw new AssertionError("attempt reports");
            } catch (ExecutionException | CancellationException e) {
                Throwable root = e instanceof ExecutionException ? e.getCause() : e;
                if (proof) {
                    if (PlanningFailure.result(root) != GraphPlan.Result.INFEASIBLE ||
                            !work.attempts().primary().fullInfeasibilityProven()) throw new AssertionError("lost proof", e);
                } else if (mode.equals("cancel")) {
                    if (!(root instanceof CancellationException)) throw e;
                } else if (!mode.equals("early") || !(root instanceof IllegalStateException)) throw e;
            }
            if (clock.hits == 0) throw new AssertionError("test did not reach " + mode);
            if (!mode.equals("early") && !mode.equals("cancel") && !account.diagnostics().contains("retained_result"))
                throw new AssertionError("optional failure not recorded " + account.diagnostics());
        } finally {
            if (retry) { work.close(); account.closeMemory(); }
        }
        if (memory.used() != 0 || c.cacheMetrics().activeSearches() != 0) throw new AssertionError("leak");
    }

    public static void main(String[] args) throws Exception {
        for (String mode : args.length == 0 ? new String[]{"time","missing","proof","retry","cache","validation","cancel","early"} : args)
            trial(mode);
    }
}
