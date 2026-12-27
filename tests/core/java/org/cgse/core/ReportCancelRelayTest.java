// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.function.LongSupplier;

/** Inject a request stop precisely while optional terminal metrics are being read. */
public final class ReportCancelRelayTest {
    enum Action { OK, CLOCK_FAULT, THROW_CANCEL, NEST_CANCEL, CANCEL, CANCEL_FAULT }
    static void check(boolean b, String text) { if (!b) throw new AssertionError(text); }

    static final class Clock implements LongSupplier {
        PlanningBudget budget;
        RequestPlanningWork<String> request;
        PlanningSnapshot<String> paid;
        Action action;
        boolean sampled;
        @Override public long getAsLong() {
            if (request != null && !sampled && StackWalker.getInstance().walk(s -> s.anyMatch(
                    f -> f.getClassName().equals(RequestPlanningWork.class.getName()) && f.getMethodName().equals("recordFirst")))) {
                sampled = true;
                check(request.result() == null, "too late to exercise a publication boundary");
                paid = request.latest();
                check(paid.plan() != null, "no admitted input to the terminal report");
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
            }
            return System.nanoTime();
        }
    }

    public static void main(String[] args) throws Exception {
        for (String config : List.of(
                "CANCEL false true",
                "CANCEL true false",
                "CANCEL_FAULT true true",
                "THROW_CANCEL false true",
                "NEST_CANCEL false true",
                "CLOCK_FAULT false true",
                "OK false true")) {
            attempt(config.split(" "));
        }
    }

    private static void attempt(String[] args) {
        var clock = new Clock();
        clock.action = Action.valueOf(args[0]);
        boolean next = Boolean.parseBoolean(args[1]);
        boolean stock = Boolean.parseBoolean(args[2]);
        var make = new GraphRecipe<>("make", "make", List.of(new GraphRecipe.Slot<>("raw", 1)), Map.of("G", 1L));
        var budget = clock.budget = new PlanningBudget(0, 1_000_000, 2_000_000, 8192, 64L << 20, () -> false, clock, next);
        var request = clock.request = new RequestPlanningWork<>(new GraphCompiler<>(List.of(make)), "G", 1,
                stock ? Map.of("raw", 1L) : Map.of(), Set.of(), null, false, false, "DEFAULT",
                CatalystPolicy.MINIMAL, false, false, budget, () -> false,
                ignored -> { throw new AssertionError("unexpected fallback"); });
        String key = clock.action + " next=" + next + " stock=" + stock;
        boolean cancelled = false;
        try {
            int remaining = 100_000;
            try {
                while (!request.advance(null)) check(--remaining > 0, "stalled");
            } catch (CancellationException stop) {
                cancelled = true;
            }
            check(clock.sampled && clock.paid != null, "terminal report not observed");
            var original = clock.paid.plan();
            check(original.feasible() == stock && original.amount() == 1 && original.target().equals("G"), "wrong witness");
            if (!stock) check(original.missing().equals(Map.of("raw", 1L)), "wrong bill");
            PlanVerifier.verifyRuntimeInventory(stock ? original : original.fundedForVerification());
            check(request.latest().plan() != null, "lost the historical witness");
            System.out.println(key + " revision=" + clock.paid.revision() + " explicitCancel=" +
                    budget.explicitlyCancelled() + " threwCancel=" + cancelled + " result=" +
                    (request.result() == null ? "-" : request.result().result()));
            boolean stop = clock.action != Action.OK && clock.action != Action.CLOCK_FAULT;
            check(stop == cancelled, "request stop bypassed at result handoff");
            check((request.result() == null) == stop, "wrong terminal result visibility");
        } finally {
            request.close();
            check(budget.reservedBytes() == 0, "residual " + budget.reservedBytes());
        }
    }
}
