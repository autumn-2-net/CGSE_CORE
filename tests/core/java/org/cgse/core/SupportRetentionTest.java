// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

/** No source can cover the whole order. Exercise both stock-view delivery and the request boundary. */
public final class SupportRetentionTest {
    private static final Map<String, Long> STOCK = Map.of("A", 1L, "B", 1L);

    private static GraphCompiler<String> compiler() {
        return new GraphCompiler<>(List.of(
                new GraphRecipe<>("a", "a", List.of(new GraphRecipe.Slot<>("A", 1)), Map.of("T", 1L)),
                new GraphRecipe<>("b", "b", List.of(new GraphRecipe.Slot<>("B", 1)), Map.of("T", 1L))));
    }

    private static void verify(GraphPlan<String> plan) {
        if (plan == null || !plan.status().executable() || !plan.initial().equals(STOCK) ||
                !plan.patternTimes().equals(Map.of("a", 1L, "b", 1L)))
            throw new AssertionError("Lost combined support");
        PlanVerifier.verify(plan);
        PlanVerifier.verifyRuntimeInventory(plan);
    }

    private static void portfolio(boolean reject) {
        var b = new PlanningBudget(0, 10_000_000, 128L << 20, () -> false, System::nanoTime);
        var channel = new PlanChannel<String>(2);
        try (var views = new GraphStockViewPortfolio<>(compiler(), "T", 2, STOCK, Set.of(), Map.of(), Set.of(),
                false, true, CatalystPolicy.MINIMAL, b, System.nanoTime())) {
            if (!reject) views.forward(channel, PlanChannel.Scope.EXACT);
            if (views.verifiedSupport() != null || views.result() != null) throw new AssertionError("Premature witness");
            boolean done;
            do {
                done = views.step();
                var paid = views.verifiedSupport();
                if (paid != null) {
                    verify(paid);
                    if (!reject) verify(channel.latest().plan());
                }
                if (channel.latest().status().originalInfeasible() || views.confirmedInfeasible())
                    throw new AssertionError("Single-source failure became a global proof");
            } while (!done);
            verify(views.result());
            verify(views.verifiedSupport());
            views.feedback(reject ? CandidateFeedback.REJECTED : CandidateFeedback.ACCEPTED);
            if (reject && (views.verifiedSupport() != null || views.result() != null))
                throw new AssertionError("Rejected witness remained deliverable");
        }
        if (!reject) verify(channel.latest().plan());
        if (b.reservedBytes() != 0) throw new AssertionError("Portfolio leaked " + b.reservedBytes());
    }

    static PlanningBudget.Exhausted exhaust(PlanningBudget b, AtomicLong clock, PlanningStatus.Stop cause) {
        try {
            switch (cause) {
                case TIMEOUT -> { clock.set(2_000_000L); b.checkpoint(); }
                case MEMORY_LIMIT -> b.reserve(Long.MAX_VALUE);
                case SEARCH_LIMIT -> b.charge(b.remainingWork() + 1);
                default -> throw new AssertionError("Unexpected limit " + cause);
            }
        } catch (PlanningBudget.Exhausted stop) {
            if (stop.limit() == cause) return stop;
            throw stop;
        }
        throw new AssertionError("No limit at " + cause);
    }

    private static void request(boolean early, PlanningStatus.Stop cause) {
        var clock = new AtomicLong();
        var b = new PlanningBudget(1, 10_000_000, 128L << 20, () -> false, clock::get);
        var owner = new GraphPlanningWork<>(compiler(), "T", 2, STOCK, false, true, b);
        long hold = 0;
        try {
            b.checkpoint();
            if (!early) {
                while (owner.latest().plan() == null || !owner.latest().plan().status().executable()) if (owner.step()) break;
                verify(owner.latest().plan());
            }
            if (cause == PlanningStatus.Stop.MEMORY_LIMIT) {
                hold = b.availableBytes();
                b.reserve(hold);
            }
            var stop = exhaust(b, clock, cause);
            long mark = b.nodes();
            var result = owner.limited(stop);
            if (b.nodes() != mark || owner.originalProofComplete()) throw new AssertionError("Limit changed search");
            if (!early) verify(result);
            else if (result.status().executable() || !result.patternTimes().isEmpty()) throw new AssertionError("Invented a witness");
        } finally {
            owner.close();
            b.release(hold);
        }
        if (b.reservedBytes() != 0) throw new AssertionError("Support leak " + b.reservedBytes());
    }

    public static void main(String[] args) {
        portfolio(true);
        portfolio(false);
        for (var cause : List.of(PlanningStatus.Stop.SEARCH_LIMIT, PlanningStatus.Stop.TIMEOUT, PlanningStatus.Stop.MEMORY_LIMIT)) {
            request(true, cause);
            request(false, cause);
        }
    }
}
