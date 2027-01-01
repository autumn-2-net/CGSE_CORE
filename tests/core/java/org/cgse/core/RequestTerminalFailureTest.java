// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;
import java.util.concurrent.*;

/** A late scheduler delivery cannot reopen a settled proof or restart a failed recovery.
 * No injected children, metadata, phases or result slots. */
public final class RequestTerminalFailureTest {
    private static final class Probe implements PlanningScheduler.Work<Boolean> {
        final String mode;
        final boolean proof, recovery;
        volatile boolean checked;
        final PlanningBudget budget;
        final RequestPlanningWork<String> request;
        Probe(String name) {
            mode = name;
            proof = mode.startsWith("proof") || mode.startsWith("bill");
            recovery = mode.startsWith("recovery");
            var recipe = new GraphRecipe<>("make", "make", List.of(new GraphRecipe.Slot<>("raw", 1L)),
                    Map.of("part", 1L));
            budget = new PlanningBudget(0, recovery ? 1 : 1_000_000, recovery ? 1 : 1_000_000,
                    0, 64L << 20, () -> false, System::nanoTime);
            request = new RequestPlanningWork<>(new GraphCompiler<>(List.of(recipe)), "part", 1,
                    Map.of(), Set.of(), null, true, false, "DEFAULT", CatalystPolicy.MINIMAL,
                    true, false, budget, () -> false, ignored -> {});
        }
        @Override public boolean advance(PlanningScheduler.Slice slice) {
            if (proof) {
                boolean done = request.advance(slice);
                var event = request.latest();
                // The original proof can be committed before the independently
                // checked bill. Cut on the event under test, not a log line.
                if (mode.startsWith("bill")) {
                    if (!event.status().originalInfeasible() || event.plan() == null) {
                        if (done) throw new AssertionError("missing bill checkpoint");
                        return false;
                    }
                } else if (done || event.plan() != null) {
                    throw new AssertionError("no proof-only checkpoint");
                } else if (!event.status().originalInfeasible()) return false;
            }
            var stop = new PlanningBudget.Exhausted(mode.startsWith("queue") ?
                    PlanningStatus.Stop.QUEUE_LIMIT : PlanningStatus.Stop.SEARCH_LIMIT, "first");
            if (mode.startsWith("bill")) {
                var plan = request.limited(stop);
                var saved = request.attempts();
                if (!saved.primary().status().originalInfeasible() || saved.fallback() != null ||
                        plan.status().plan() != PlanningStatus.Plan.REFILL || !plan.missing().equals(Map.of("raw", 1L)) ||
                        !plan.patternTimes().equals(Map.of("make", 1L)) || plan.status().executable())
                    throw new AssertionError("Lost bill " + saved);
                PlanVerifier.verify(plan.fundedForVerification());
                if (mode.contains("Close")) request.close();
                long work = budget.nodes();
                if (!request.advance(slice) || request.result() != plan || request.limited(stop) != plan ||
                        !saved.equals(request.attempts()) || work != budget.nodes())
                    throw new AssertionError("Reopened a completed plan");
                return true;
            }
            RuntimeException original;
            try {
                request.limited(stop);
                throw new AssertionError("unexpected first plan");
            } catch (RuntimeException failure) { original = failure; }
            var reports = request.attempts();
            if (reports.primary() == null || reports.primary().status().originalInfeasible() != proof ||
                    (reports.fallback() != null) != recovery ||
                    (proof ? PlanningFailure.status(original).proof() != PlanningStatus.Proof.INFEASIBLE : original != stop))
                throw new AssertionError("bad fixture " + reports, original);
            if (mode.contains("Close")) request.close();
            long before = budget.nodes();
            if (mode.contains("Cancel")) budget.cancel();
            RuntimeException repeated;
            try {
                if (mode.endsWith("Slice")) request.advance(slice);
                else request.limited(new PlanningBudget.Exhausted(PlanningStatus.Stop.TIMEOUT, "late"));
                throw new AssertionError("reopened terminal request " + request.attempts());
            } catch (RuntimeException failure) { repeated = failure; }
            if (mode.contains("Cancel")) {
                if (!(repeated instanceof CancellationException)) throw new AssertionError("cancel hidden", repeated);
            } else if (!java.util.Objects.equals(PlanningFailure.status(repeated), PlanningFailure.status(original)) ||
                       !proof && repeated != original || !request.attempts().equals(reports) ||
                       budget.nodes() != before || request.fallbackMode()) {
                throw new AssertionError("lost terminal outcome " + mode + " " + request.attempts(), repeated);
            }
            checked = true;
            return true;
        }
        @Override public Boolean result() {
            if (mode.contains("Cancel")) throw new AssertionError("cancel exposed a result");
            return true;
        }
        @Override public void close() { request.close(); }
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 0) args = new String[]{"bill", "billClose", "proof", "proofClose", "proofCloseSlice", "proofCloseCancel",
                "recovery", "recoverySlice", "recoveryCloseSlice", "queue", "queueCloseSlice", "queueCancel"};
        for (var mode : args) {
            var probe = new Probe(mode);
            try (var scheduler = new PlanningScheduler(1, 2, 1, 10_000_000L)) {
                try {
                    scheduler.submit(probe, probe.budget).get(20, TimeUnit.SECONDS);
                    if (mode.contains("Cancel")) throw new AssertionError("scheduler hid cancellation");
                } catch (CancellationException cancelled) {
                    if (!mode.contains("Cancel") || !probe.checked)
                        throw new AssertionError("terminal checks did not complete " + mode, cancelled);
                }
            }
            if (probe.budget.reservedBytes() != 0) throw new AssertionError("memory leak");
        }
    }
}
