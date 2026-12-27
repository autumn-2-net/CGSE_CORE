// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.List;
import java.util.Map;

/** Only a successful independent physical check of this instance is reusable. */
public final class RuntimeFundingReuseTest {
    private static final class Key {
        private int reads;
        @Override public int hashCode() { reads++; return super.hashCode(); }
    }

    private static void reject(Runnable operation) {
        try {
            operation.run();
            throw new AssertionError("invalid plan or ownership accepted");
        } catch (IllegalArgumentException expected) {
            // Failing a physical check cannot populate a receipt.
        }
    }

    private static void test(GraphJobRuntime.Backend backend, boolean nested) {
        var feed = new Key();
        var goal = new Key();
        var recipe = new GraphRecipe<>("p", "p", List.of(new GraphRecipe.Slot<>(feed, 1)), Map.of(goal, 1L));
        PlanStep steps = nested ? new PlanStep.Repeat(new PlanStep.Batch("p", 1), 2)
                : new PlanStep.Sequence(List.of(new PlanStep.Batch("p", 2)));
        var plan = new GraphPlan<>(goal, 2, false, steps, Map.of("p", recipe),
                Map.of(feed, 2L), Map.of(), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
        PlanVerifier.verify(plan);
        int before = feed.reads;
        plan.verifyFunding(true);
        if (before != feed.reads) throw new AssertionError("replayed verified prefix");
        PlanVerifier.verify(plan);
        if (before == feed.reads) throw new AssertionError("independent check skipped");

        var runtime = new GraphJobRuntime<>(plan, Map.of(feed, 2L), Map.of(), Map.of(), backend);
        var restored = new GraphJobRuntime<>(runtime.snapshot());
        if (!runtime.snapshot().equals(restored.snapshot())) throw new AssertionError("round trip");
        reject(() -> new GraphJobRuntime<>(plan, Map.of(feed, 1L), Map.of(), Map.of(), backend));
        reject(() -> new GraphJobRuntime<>(plan, Map.of(feed, 2L), Map.of(feed, 1L), Map.of(), backend));
        var shorted = GraphPlan.ownedRefill(plan, steps, plan.recipes(), Map.of(feed, BigInteger.ONE),
                Map.of(), plan.result(), 0);
        shorted.markNetProductionVerified();
        var changed = GraphPlan.ownedRefill(plan, new PlanStep.Batch("p", 3), plan.recipes(), plan.initialExact(),
                Map.of(), plan.result(), 0);
        var other = new GraphRecipe<>("p", "p", List.of(new GraphRecipe.Slot<>(feed, 2)), Map.of(goal, 1L));
        var rebound = GraphPlan.ownedRefill(plan, steps, Map.of("p", other), plan.initialExact(),
                Map.of(), plan.result(), 0);
        var deficit = GraphPlan.ownedRefill(plan, steps, plan.recipes(), plan.initialExact(),
                Map.of(feed, BigInteger.ONE), plan.result(), 0);
        for (var bad : List.of(shorted, changed, rebound, deficit)) {
            reject(() -> bad.verifyFunding(true));
            reject(() -> new GraphJobRuntime<>(bad, bad.initial(), Map.of(), Map.of(), backend));
        }

        var tooWide = GraphPlan.ownedRefill(plan, steps, plan.recipes(),
                Map.of(feed, BigInteger.ONE.shiftLeft(63)), Map.of(), plan.result(), 0);
        PlanVerifier.verify(tooWide);
        try {
            PlanVerifier.checkInventory(tooWide, true);
            throw new AssertionError("funding receipt skipped long storage check");
        } catch (ArithmeticException expected) {}
    }

    public static void main(String[] args) {
        for (var backend : GraphJobRuntime.Backend.values()) {
            test(backend, false);
            test(backend, true);
        }
    }
}
