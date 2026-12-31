// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

/** Request and budget can be cancelled using distinct public suppliers. */
public final class CallerCancelRelayTest {
    enum Signal { REQUEST, ACCOUNT, SHARED, EXPLICIT, WRAPPED }
    static void check(boolean ok, String text) { if (!ok) throw new AssertionError(text); }
    static GraphRecipe<String> make(String id, String input, long n, String output) {
        return new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>(input, n)), Map.of(output, 1L));
    }
    public static void main(String[] args) {
        for (var signal : Signal.values()) {
            attempt(signal, false);
            attempt(signal, true);
        }
    }

    private static void attempt(Signal signal, boolean afterReceipt) {
        var stop = new AtomicBoolean();
        BooleanSupplier active = () -> {
            if (signal == Signal.WRAPPED && stop.getAndSet(false))
                throw new IllegalStateException(new CancellationException("one-shot"));
            return stop.get();
        };
        BooleanSupplier other = () -> false;
        var budget = new PlanningBudget(0, 2_000_000, 2_000_000, 8192, 64L << 20,
                signal == Signal.ACCOUNT || signal == Signal.SHARED ? active : other, System::nanoTime);
        var rows = List.of(make("useX", "X", 1, "A"), make("X", "raw", 100, "X"),
                make("useY", "Y", 1, "A"), make("Y", "raw", 1, "Y"), make("finish", "A", 1, "G"));
        var request = new RequestPlanningWork<>(new GraphCompiler<>(rows), "G", 2, Map.of(), Set.of(), null,
                false, true, "DEFAULT", CatalystPolicy.MINIMAL, false, false, budget,
                signal == Signal.REQUEST || signal == Signal.SHARED || signal == Signal.WRAPPED ? active : other,
                ignored -> { throw new AssertionError("unexpected fallback"); });
        String key = signal + " afterReceipt=" + afterReceipt;
        try {
            int before = 0;
            do {
                check(!request.advance(null), "no active primary solve");
                check(++before < 200_000, "initial handoff not reached");
            } while (afterReceipt && request.latest().plan() == null);
            var saved = request.latest();
            check(request.result() == null, "not an active request");
            long nodes = budget.nodes();
            if (signal == Signal.EXPLICIT) budget.cancel();
            else stop.set(true);
            int advanced = 0;
            boolean cancelled = false;
            try {
                while (!request.advance(null)) check(++advanced < 200_000, "no termination");
            } catch (CancellationException expected) {
                cancelled = true;
            }
            stop.set(false);
            try {
                request.limited(new PlanningBudget.Exhausted(PlanningBudget.Limit.MEMORY_LIMIT));
                throw new AssertionError("retry after cancellation delivered a partial result");
            } catch (CancellationException expected) {}
            var now = request.latest();
            System.out.println(key + " initialCalls=" + before + " additionalCalls=" + advanced +
                    " extraWork=" + (budget.nodes() - nodes) + " revision=" + saved.revision() + "/" + now.revision()
                    + " cancelled=" + cancelled);
            check(cancelled && request.result() == null && request.reuseCandidate() == null, "stop lost");
            if (afterReceipt) {
                check(now.plan() != null, "history discarded");
                PlanVerifier.verifyRuntimeInventory(saved.plan().fundedForVerification());
            }
            check(budget.nodes() == nodes, "charged new work after caller cancellation between advances");
        } finally {
            request.close();
            check(budget.reservedBytes() == 0, "residual " + budget.reservedBytes());
        }
    }
}
