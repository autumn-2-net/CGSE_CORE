// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.function.LongSupplier;

/** A published witness remains readable even if the caller cancels during terminal reporting. */
public final class ReportCancelRelayTest {
    private enum Action { OK, CLOCK_FAULT, THROW_CANCEL, NEST_CANCEL, CANCEL, CANCEL_FAULT }

    private static final class Clock implements LongSupplier {
        final Action action;
        PlanningBudget budget;
        RequestPlanningWork<String> request;
        PlanningSnapshot<String> paid;

        Clock(Action action) { this.action = action; }

        @Override public long getAsLong() {
            // No deadlines or timing probes. The first elapsed-time read with an
            // admitted plan, before delivery to the caller, is the optional report.
            if (request == null || paid != null || request.latest().plan() == null) return 0;
            if (request.result() != null || request.attempts().primary() != null)
                throw new AssertionError("late report");
            paid = request.latest();
            switch (action) {
                case OK -> {}
                case CANCEL -> budget.cancel();
                case CLOCK_FAULT -> throw new IllegalStateException("report only");
                case THROW_CANCEL -> throw new CancellationException("stop directly");
                case NEST_CANCEL -> throw new IllegalStateException("nested stop", new CancellationException("caller"));
                case CANCEL_FAULT -> {
                    budget.cancel();
                    throw new IllegalStateException("stop with report fault");
                }
            }
            return 1;
        }
    }

    public static void main(String[] args) {
        for (var action : Action.values())
            for (boolean stock : List.of(false, true)) attempt(action, stock);
    }

    private static void attempt(Action action, boolean stock) {
        var clock = new Clock(action);
        var make = new GraphRecipe<>("make", "make", List.of(new GraphRecipe.Slot<>("raw", 1)), Map.of("G", 1L));
        var compiler = new GraphCompiler<>(List.of(make));
        var budget = clock.budget = new PlanningBudget(0, 1_000_000, 2_000_000, 8192, 64L << 20, () -> false, clock);
        var request = clock.request = new RequestPlanningWork<>(compiler, "G", 1,
                stock ? Map.of("raw", 1L) : Map.of(), Set.of(), null, false, false, "DEFAULT",
                CatalystPolicy.MINIMAL, false, false, budget, () -> false,
                ignored -> { throw new AssertionError("unexpected fallback"); });
        var source = request.updates();
        boolean cancelled = false;
        try {
            while (!request.advance(null)) {}
        } catch (CancellationException stop) {
            cancelled = true;
        } finally {
            request.close();
        }
        if (budget.reservedBytes() != 0 || compiler.cacheMetrics().activeSearches() != 0)
            throw new AssertionError("retained work");
        if (clock.paid == null || source.latest().plan() != clock.paid.plan())
            throw new AssertionError("lost the historical witness");
        var original = clock.paid.plan();
        if (original.status().executable() != stock || original.amount() != 1 || !original.target().equals("G") ||
                !original.missing().equals(stock ? Map.of() : Map.of("raw", 1L))) throw new AssertionError("wrong witness");
        PlanVerifier.verifyRuntimeInventory(original.fundedForVerification());
        boolean stop = action != Action.OK && action != Action.CLOCK_FAULT;
        if (stop != cancelled || request.result() != (stop ? null : original))
            throw new AssertionError("handoff " + action + ", stock=" + stock);
        if ((action == Action.CLOCK_FAULT || action == Action.CANCEL_FAULT) && !budget.diagnostics().contains("report_clock"))
            throw new AssertionError("unreported timing failure");
    }
}
