// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/** Cancelling an observation of a trial wave must not cancel its completion barrier. */
public final class ProgramObservationTest {
    private static GraphRecipe<String> convert(String in, String out) {
        return new GraphRecipe<>(in, in, List.of(new GraphRecipe.Slot<>(in, 1)), Map.of(out, 1L));
    }

    public static void main(String[] args) throws Exception {
        run(false);
        run(true);
    }

    private static void run(boolean retire) throws Exception {
        var budget = new PlanningBudget(0, 1_000_000, 8L << 20, () -> false, System::nanoTime);
        var rules = List.of(convert("a", "b"), convert("b", "a"), convert("ore", "goal"));
        var recipes = Map.of("a", rules.get(0), "b", rules.get(1), "ore", rules.get(2));
        var steps = new ArrayList<PlanStep>();
        for (int i = 0; i < 6; i++) {
            steps.add(new PlanStep.Batch("a", 1));
            steps.add(new PlanStep.Batch("b", 1));
        }
        steps.add(new PlanStep.Batch("ore", 1));
        var original = new GraphPlan<>("goal", 1, false, new PlanStep.Sequence(steps), recipes,
                Map.of("a", 1L, "ore", 1L), Map.of(), Map.of("a", 1L), PlanningStatus.refill(false).in(PlanningStatus.Model.INCOMPLETE), 0, 0);
        PlanVerifier.verify(original.fundedForVerification());
        var channel = new PlanChannel<String>(1);
        channel.select(original);
        var trials = new ProgramPortfolio<>(budget, new GraphCompiler<>(rules), channel, Map.of("ore", 1L),
                Set.of(), Map.of(), true, CatalystPolicy.MINIMAL, System.nanoTime());
        trials.observe(original);

        // Hold the other worker until the first dependency has been observed.
        var entered = new CompletableFuture<Void>();
        var release = new CompletableFuture<Void>();
        var order = new PlanningScheduler.Work<GraphPlan<String>>() {
            boolean observed;
            CompletableFuture<?> receipt;

            public boolean advance(PlanningScheduler.Slice slice) {
                if (receipt != null) {
                    if (!receipt.isDone()) return false;
                    receipt.join();
                    return true;
                }
                while (slice.nextUncharged()) {
                    if (trials.primary(slice, false)) return true;
                    var waiting = trials.waitingFor();
                    if (waiting == null) continue;
                    if (!observed) {
                        observed = waiting.cancel(false);
                        if (retire) {
                            // Both workers are occupied. A retired owner cannot
                            // release leases that queued suppliers still hold.
                            receipt = trials.waitingFor();
                            if (receipt.isDone()) throw new AssertionError("Cancelled the private drain");
                            trials.close();
                            trials.close();
                        }
                        release.complete(null);
                    }
                    return false;
                }
                return false;
            }

            public CompletableFuture<?> waitingFor() { return receipt == null ? trials.waitingFor() : receipt; }
            public GraphPlan<String> result() { return channel.settle(trials.retained(original), PlanningStatus.Stop.COMPLETED, PlanningStatus.Model.COMPLETE); }
            public void close() { trials.close(); }
        };
        try (var scheduler = new PlanningScheduler(2, 2, 4096, Long.MAX_VALUE)) {
            var held = scheduler.submit(new PlanningScheduler.Work<Boolean>() {
                public boolean advance(PlanningScheduler.Slice slice) {
                    entered.complete(null);
                    release.orTimeout(10, TimeUnit.SECONDS).join();
                    return true;
                }

                public Boolean result() { return true; }
            }, new PlanningBudget(0, 1000, () -> false));
            try {
                entered.get(10, TimeUnit.SECONDS);
                var plan = scheduler.submit(order, budget).get(10, TimeUnit.SECONDS);
                if (!order.observed) throw new AssertionError("Did not observe a parallel visit");
                if (retire) {
                    if (plan.status().executable() || !plan.missing().equals(Map.of("a", 1L)))
                        throw new AssertionError("A retired candidate was published");
                } else if (!plan.status().executable() || !plan.initialExact().keySet().equals(Set.of("ore"))) {
                    throw new AssertionError("Observer lost the funded improvement");
                }
                PlanVerifier.verify(plan.fundedForVerification());
                PlanVerifier.verifyRuntimeInventory(plan.fundedForVerification());
                if (budget.reservedBytes() != 0) throw new AssertionError("Trial workspace leaked");
            } finally {
                release.complete(null);
                held.get(10, TimeUnit.SECONDS);
            }
        }
    }
}
