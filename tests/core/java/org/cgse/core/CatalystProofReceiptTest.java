// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

/** A later attempt to explain a proven shortage cannot revoke the inventory proof. */
public final class CatalystProofReceiptTest {
    private static final GraphCompiler<String> SOURCE = new GraphCompiler<>(List.of(
            new GraphRecipe<>("make", "make", List.of(new GraphRecipe.Slot<>("ore", 1)), Map.of("g", 1L))));
    private static void check(String mode) throws Exception {
        boolean restricted = mode.startsWith("local");
        boolean stop = mode.endsWith("Stop");
        boolean missing = mode.startsWith("bill");
        boolean scheduled = mode.startsWith("scheduled");
        var b = new PlanningBudget(0, 1_000_000, 1_000_000, 0, 16L << 20, () -> false,
                System::nanoTime, !mode.contains("Legacy"));
        var calls = new AtomicInteger();
        var owner = new CatalystPlanningWork<>(CatalystPolicy.STOCK, b, policy -> {
            int trial = calls.getAndIncrement();
            if (trial > 0) {
                if (mode.startsWith("cancel")) throw new CancellationException();
                if (mode.startsWith("fatal")) throw new CompletionException(new AssertionError("fatal trial"));
                if (mode.startsWith("wrapped")) throw new CompletionException(new IllegalStateException("factory"));
                if (mode.startsWith("exhausted")) throw new PlanningBudget.Exhausted(PlanningBudget.Limit.TIMEOUT);
                if (!missing && !stop) throw new IllegalStateException("factory");
            }
            return new GraphPlanningWork<>(SOURCE, "g", 2, Map.of(), Set.of(), Map.of(), false, true,
                    b, restricted ? GraphMode.ACYCLIC : GraphMode.FULL).catalysts(policy).missingPreview(trial > 0);
        });
        try {
            GraphPlan<String> plan;
            if (scheduled) {
                try (var scheduler = new PlanningScheduler(1, 1, 1, 1_000_000L)) {
                    plan = scheduler.submit(owner, b).get(20, TimeUnit.SECONDS);
                }
            } else {
                while (!owner.step()) if (calls.get() > 1 && stop) break;
                plan = stop ? owner.limited(new PlanningBudget.Exhausted(PlanningBudget.Limit.SEARCH_LIMIT)) : owner.result();
            }
            if (restricted && stop) {
                if (owner.originalProofComplete() || plan.result() == GraphPlan.Result.INFEASIBLE)
                    throw new AssertionError("Restricted proof escaped");
                return;
            }
            if (restricted || mode.startsWith("fatal") || mode.startsWith("cancel")) throw new AssertionError("masked failure");
            if (calls.get() != 2 || !owner.originalProofComplete() ||
                    plan.result() != (missing ? GraphPlan.Result.MISSING_INPUT : GraphPlan.Result.INFEASIBLE))
                throw new AssertionError("Lost proof " + calls + " " + plan.result());
            if (missing) {
                if (!plan.missing().equals(Map.of("ore", 2L))) throw new AssertionError("bill");
                PlanVerifier.verify(plan.fundedForVerification());
            } else if (!plan.recipes().isEmpty() || !plan.missingExact().isEmpty()) throw new AssertionError("partial word");
            if (!owner.step() || owner.limited(new PlanningBudget.Exhausted(PlanningBudget.Limit.MEMORY_LIMIT)) != plan)
                throw new AssertionError("redelivery");
        } catch (CancellationException expected) {
            if (!mode.startsWith("cancel")) throw expected;
        } catch (IllegalStateException expected) {
            if (!restricted || !"factory".equals(expected.getMessage())) throw expected;
        } catch (AssertionError error) {
            if (!mode.startsWith("fatal") || !"fatal trial".equals(error.getMessage())) throw error;
        } finally {
            owner.close();
            if (b.reservedBytes() != 0L) throw new AssertionError("unreleased workspace");
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 0) args = "trial trialLegacy wrapped exhausted scheduled scheduledLegacy laterStop laterLegacyStop bill billLegacy local localStop cancel fatal".split(" ");
        for (String mode : args) check(mode);
    }
}
