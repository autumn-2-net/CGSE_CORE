// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;

/** A no-stock proof and a verified execution against a specific refill are compatible. */
public final class ProvenPreviewReceiptTest {
    private static GraphCompiler<String> chain(boolean depth) {
        var source = new GraphRecipe<>("r", "r", List.of(new GraphRecipe.Slot<>("ore", 3)), Map.of(depth ? "x" : "g", 1L));
        var step = new GraphRecipe<>("s", "s", List.of(new GraphRecipe.Slot<>("x", 1)), Map.of("g", 1L));
        var other = new GraphRecipe<>("a", "a", List.of(new GraphRecipe.Slot<>("alt", 17)), Map.of("g", 1L));
        return new GraphCompiler<>(depth ? List.of(step, source, other) : List.of(source, other));
    }

    private static final Map<String, Long> STOCK = Map.of("ore", 1L);

    private static void verify(GraphPlan<String> plan, boolean bounded) {
        if (!plan.missingExact().equals(Map.of("ore", BigInteger.valueOf(5))) ||
                !plan.initialExact().equals(Map.of("ore", BigInteger.valueOf(6))) ||
                plan.feasible() || plan.conditionalPreview() != bounded ||
                !bounded && plan.result() != GraphPlan.Result.MISSING_INPUT)
            throw new AssertionError("Lost paid bill: " + plan.result() + " " + plan.missingExact());
        PlanVerifier.verify(plan.fundedForVerification());
    }

    private static void direct(String mode) {
        var now = new AtomicLong();
        var b = new PlanningBudget(1, 2_000_000, 2_000_000, 0, 32L << 20, () -> false, now::get, mode.contains("Next"));
        var gp = new GraphPlanningWork<>(chain(mode.contains("Chain")), "g", 2, STOCK, false, true, b)
                .catalysts(CatalystPolicy.MINIMAL);
        try {
            while (!gp.originalProofComplete()) if (gp.step()) throw new AssertionError("no checkpoint");
            if (!b.diagnostics().contains("positive_refill@")) throw new AssertionError("missing precondition " + b.diagnostics());
            if (mode.startsWith("cancel")) {
                b.cancel();
                try { gp.limited(new PlanningBudget.Exhausted(PlanningBudget.Limit.SEARCH_LIMIT)); }
                catch (CancellationException ok) { return; }
                throw new AssertionError("masked cancellation");
            }
            if (mode.startsWith("memory")) gp.limited(new PlanningBudget.Exhausted(PlanningBudget.Limit.MEMORY_LIMIT));
            else {
                if (mode.startsWith("clock")) now.set(2_000_000);
                if (mode.startsWith("work")) b.charge(b.remainingWork());
                while (!gp.step()) {}
            }
            var answer = gp.result();
            verify(answer, false);
            if (!gp.originalProofComplete() || b.failureDetail().contains("MISSING_PREVIEW_UNAVAILABLE"))
                throw new AssertionError("proof and bill disagree");
            if (answer != gp.limited(new PlanningBudget.Exhausted(PlanningBudget.Limit.GRAPH_LIMIT)))
                throw new AssertionError("late overwrite");
        } finally {
            gp.close();
            if (b.reservedBytes() != 0) throw new AssertionError("leak");
        }
    }

    private static void throughRequest(boolean bounded, boolean next) throws Exception {
        var b = new PlanningBudget(0, 2_000_000, 2_000_000, 0, 32L << 20, () -> false, System::nanoTime, next);
        var rq = new RequestPlanningWork<>(chain(true), "g", 2, STOCK, Set.of(), null, false, false, "DEFAULT",
                CatalystPolicy.MINIMAL, true, bounded, b, () -> false, ignored -> {});
        try (var scheduler = new PlanningScheduler(1, 2, 1, 1000000)) {
            var answer = scheduler.submit(new PlanningScheduler.Work<GraphPlan<String>>() {
                public boolean advance(PlanningScheduler.Slice slice) {
                    if (rq.advance(slice)) throw new AssertionError("no proof checkpoint");
                    if (!b.diagnostics().contains("order_proven_infeasible;")) return false;
                    if (!b.diagnostics().contains("positive_refill@")) throw new AssertionError(b.diagnostics());
                    return rq.limited(new PlanningBudget.Exhausted(PlanningBudget.Limit.MEMORY_LIMIT)) != null;
                }

                public GraphPlan<String> result() { return rq.result(); }
                public void close() { rq.close(); }
            }, b).get(20, TimeUnit.SECONDS);
            verify(answer, bounded);
            var report = rq.attempts().primary();
            if (rq.attempts().fallback() != null || report == null || report.fullInfeasibilityProven() == bounded ||
                    report.stoppedBy() != PlanningBudget.Limit.MEMORY_LIMIT ||
                    bounded && b.failureDetail().startsWith("PROVEN_INFEASIBLE:") || b.reservedBytes() != 0)
                throw new AssertionError("wrong proof scope " + rq.attempts() + " " + b.failureDetail());
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 0) args = "clock clockNext clockChain workChain workNext memory memoryChainNext cancel full fullChainNext request requestNext bounded boundedNext".split(" ");
        for (String mode : args) {
            if (mode.startsWith("request") || mode.startsWith("bounded"))
                throughRequest(mode.startsWith("bounded"), mode.endsWith("Next"));
            else direct(mode);
        }
    }
}
