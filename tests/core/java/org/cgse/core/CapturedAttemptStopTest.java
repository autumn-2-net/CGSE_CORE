// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

/** Capture with a single binding: the owner must report a stop even when a stronger result survives. */
public final class CapturedAttemptStopTest {
    private static final class Order implements PlanningScheduler.Work<GraphPlan<String>> {
        final PlanningBudget b;
        final RequestPlanningWork<String> owner;
        final boolean stop;
        final long localCut;
        long before;
        boolean cut;

        Order(String mode, long localCut) {
            this.localCut = localCut;
            boolean complete = !mode.equals("omitted");
            stop = !mode.equals("noise");
            var slot = new CapturedRecipe.Input<>(1, List.of(
                    new CapturedRecipe.Candidate<>(new CapturedRecipe.Amount<>("raw", 1), null, false)));
            var recipe = new CapturedRecipe<>(List.of(slot), List.of(new CapturedRecipe.Amount<>("part", 1)), true, false);
            var catalog = new CapturedCatalog<>(List.of(new CapturedCatalog.Entry<>("make", "make", recipe)), complete);
            b = new PlanningBudget(0, 1_000_000, 1_000_000, 0, 64L << 20,
                    () -> false, System::nanoTime);
            if (!stop) b.exhausted(PlanningStatus.Stop.GRAPH_LIMIT, "Recovered optional probe");
            owner = new RequestPlanningWork<>(null, catalog, "part", 1, stop ? Map.of() : Map.of("raw", 1L),
                    Set.of(), null, true, false, "DEFAULT", CatalystPolicy.STOCK,
                    complete, !complete, b, () -> false, ignored -> {});
        }

        @Override public boolean advance(PlanningScheduler.Slice slice) {
            boolean done = owner.advance(slice);
            // Omitted suppliers cannot publish a global proof. Interrupt
            // its local search at the same service as the complete control.
            if (!done && stop && !cut && (owner.latest().status().originalInfeasible() ||
                    localCut >= 0 && b.searchWork() >= localCut)) {
                before = b.searchWork();
                cut = true;
                b.charge(b.remainingWork());
                b.compilationCharge(b.remainingCompilationWork());
            }
            return done;
        }

        @Override public PlanningBudget activeBudget() { return owner.activeBudget(); }
        @Override public GraphPlan<String> result() { return owner.result(); }
        @Override public GraphPlan<String> limited(PlanningBudget.Exhausted limit) { return owner.limited(limit); }
        @Override public CompletableFuture<?> waitingFor() { return owner.waitingFor(); }
        @Override public void close() { owner.close(); }
    }

    public static void main(String[] args) throws Exception {
        long provedAt = -1;
        for (String mode : args.length == 0 ? new String[]{"interrupted", "noise", "omitted"} : args) {
            if (mode.equals("omitted") && provedAt < 0) provedAt = run("interrupted", -1);
            long before = run(mode, mode.equals("omitted") ? provedAt : -1);
            if (mode.equals("interrupted")) provedAt = before;
        }
    }

    private static long run(String mode, long localCut) throws Exception {
        var order = new Order(mode, localCut);
        PlanningStatus result;
        try (var scheduler = new PlanningScheduler(1, 2, 1, 10_000_000)) {
            try {
                var plan = scheduler.submit(order, order.b).get(10, TimeUnit.SECONDS);
                result = plan.status();
                if (plan.status().executable()) PlanVerifier.verify(plan);
            } catch (ExecutionException failure) {
                result = PlanningFailure.status(failure);
            }
        }
        var attempts = order.owner.attempts();
        var report = attempts.primary();
        System.out.println(mode + " " + result + " " + attempts);
        if (report == null || attempts.fallback() != null) throw new AssertionError("Unexpected attempt owner");
        if (!order.stop) {
            if (report.status().stop() != PlanningStatus.Stop.COMPLETED || report.lastObservedLimit() != PlanningStatus.Stop.GRAPH_LIMIT ||
                    report.status().originalInfeasible() || !order.owner.result().status().executable())
                throw new AssertionError("Optional limit promoted to a terminal stop");
        } else if (mode.equals("omitted")) {
            if (!order.cut || report.status().stop() != PlanningStatus.Stop.SEARCH_LIMIT ||
                    report.status().originalInfeasible() || result.proof() == PlanningStatus.Proof.INFEASIBLE)
                throw new AssertionError("Omitted providers cannot support a root proof");
        } else {
            if (!order.cut || result.proof() != PlanningStatus.Proof.INFEASIBLE || !report.status().originalInfeasible() ||
                    report.status().preview() || !report.status().equals(result))
                throw new AssertionError("Missing original proof " + order.b.diagnostics());
            if (report.status().stop() != PlanningStatus.Stop.SEARCH_LIMIT ||
                    report.lastObservedLimit() != PlanningStatus.Stop.SEARCH_LIMIT)
                throw new AssertionError("Capture dropped the child's terminal stop");
        }
        if (order.b.reservedBytes() != 0) throw new AssertionError("Leaked memory");
        return order.before;
    }
}
