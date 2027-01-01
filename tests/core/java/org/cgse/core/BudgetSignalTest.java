// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;

/** Fractional debits, saturation and cancellation share the cumulative hard stop. */
public final class BudgetSignalTest {
    private static void require(boolean ok) {
        if (!ok) throw new AssertionError();
    }

    private static void rejected(Runnable charge) {
        try {
            charge.run();
            throw new AssertionError("expected work refusal");
        } catch (PlanningBudget.Exhausted stop) {
            require(stop.limit() == PlanningStatus.Stop.SEARCH_LIMIT);
        }
    }

    private static void check(boolean compile, boolean overflow) {
        var stop = new AtomicBoolean();
        long limit = overflow ? Long.MAX_VALUE : 1;
        var b = new PlanningBudget(0, limit, limit, 0, 1L << 20, stop::get, System::nanoTime);
        require(!b.workRejected());
        b.exhausted(PlanningStatus.Stop.GRAPH_LIMIT, "local graph");
        b.exhausted(PlanningStatus.Stop.SEARCH_LIMIT, "local scout");
        require(!b.workRejected());
        b.compilationScan();
        b.operation(PlanningBudget.Operation.SCAN, 0);
        if (!overflow) {
            rejected(b::requireSearchRoom);
            require(!b.workRejected());
            for (int i = 1; i < 4; i++) {
                b.compilationScan();
                b.operation(PlanningBudget.Operation.SCAN, 0);
            }
            require(!b.workRejected() && b.remainingWork() == 0 && b.remainingCompilationWork() == 0);
        }
        long debit = overflow ? Long.MAX_VALUE : 1;
        rejected(() -> { if (compile) b.compilationCharge(debit); else b.charge(debit); });
        require(b.workRejected());
        b.failureDetail("a parent retained its own diagnostics");
        b.exhausted(PlanningStatus.Stop.GRAPH_LIMIT, "unrelated observation");
        require(b.workRejected());
        var independent = b.reviewAttempt(() -> false);
        independent.charge(1);
        independent.compilationCharge(1);
        require(!independent.workRejected());
        var old = b.nodes();
        stop.set(true);
        try {
            b.charge(1);
            throw new AssertionError("cancellation lost");
        } catch (CancellationException expected) {
            require(b.nodes() == old);
        }
    }

    public static void main(String[] args) {
        for (var compile : new boolean[]{false, true})
            for (var overflow : new boolean[]{false, true}) check(compile, overflow);
    }
}
