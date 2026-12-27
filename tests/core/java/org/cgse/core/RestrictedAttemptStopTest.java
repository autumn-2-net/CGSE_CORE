// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

/** Restricted proofs are local, terminal stop reasons still belong to their enclosing attempt. */
public final class RestrictedAttemptStopTest {
    private static final class Order implements PlanningScheduler.Work<GraphPlan<String>> {
        final PlanningBudget b;
        final RequestPlanningWork<String> owner;
        final boolean stop, retry;
        boolean cut;

        Order(String mode, long allowance) {
            boolean complete = !mode.equals("omitted");
            stop = !mode.equals("noise");
            retry = mode.equals("retry") || mode.equals("capturedRetry");
            boolean plain = mode.equals("acyclic") || mode.equals("retry");
            var slot = new CapturedRecipe.Input<>(1, List.of(
                    new CapturedRecipe.Candidate<>(new CapturedRecipe.Amount<>("raw", 1), null, false)));
            var recipe = new CapturedRecipe<>(List.of(slot), List.of(new CapturedRecipe.Amount<>("part", 1)), true, false);
            var catalog = new CapturedCatalog<>(List.of(new CapturedCatalog.Entry<>("make", "make", recipe)), complete);
            b = new PlanningBudget(0, allowance, allowance, 0, 64L << 20,
                    () -> false, System::nanoTime, !mode.equals("graph"));
            if (!stop) b.exhausted(PlanningBudget.Limit.GRAPH_LIMIT, "Recovered optional probe");
            var direct = new GraphCompiler<>(List.of(new GraphRecipe<>("make", "make",
                    List.of(new GraphRecipe.Slot<>("raw", 1)), Map.of("part", 1L))));
            owner = new RequestPlanningWork<>(plain ? direct : null, plain ? null : catalog, "part", 1,
                    stop ? Map.of() : Map.of("raw", 1L),
                    Set.of(), null, true, false, "DEFAULT", CatalystPolicy.STOCK,
                    retry, !complete, b, () -> false, ignored -> {});
            if (retry) b.compilationCharge(b.remainingCompilationWork());
            else if (complete) owner.graphMode(GraphMode.ACYCLIC);
        }

        @Override public boolean advance(PlanningScheduler.Slice slice) {
            boolean done = owner.advance(slice);
            var account = activeBudget();
            if (!done && stop && !cut && (!retry || account != b) &&
                    account.diagnostics().contains("order_proven_infeasible;")) {
                cut = true;
                account.charge(account.remainingWork());
                account.compilationCharge(account.remainingCompilationWork());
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
        // Exercise both a proof without a paid word and a paid conditional
        // word before the identical cut. Neither establishes global infeasibility.
        for (long work : new long[]{4096, 1_000_000}) run(work, args);
    }

    private static void run(long work, String[] args) throws Exception {
        for (String mode : args.length == 0 ? new String[]{"omitted", "acyclic", "captured", "noise", "retry", "capturedRetry"} : args) {
            var order = new Order(mode, work);
            GraphPlan.Result result;
            try (var scheduler = new PlanningScheduler(1, 2, 1, 10_000_000)) {
                try {
                    var plan = scheduler.submit(order, order.b).get(10, TimeUnit.SECONDS);
                    result = plan.result();
                    if (plan.feasible()) PlanVerifier.verify(plan);
                } catch (ExecutionException failure) {
                    result = PlanningFailure.result(failure);
                }
            }
            var attempts = order.owner.attempts();
            var report = order.retry ? attempts.fallback() : attempts.primary();
            System.out.println(mode + " " + result + " " + attempts);
            if (report == null || (attempts.fallback() != null) != order.retry) throw new AssertionError("Unexpected attempt owner");
            if (!order.stop) {
                if (report.stoppedBy() != null || report.lastObservedLimit() != PlanningBudget.Limit.GRAPH_LIMIT ||
                        report.fullInfeasibilityProven() || !order.owner.result().feasible())
                    throw new AssertionError("Optional limit promoted to a terminal stop");
            } else {
                boolean paid = work == 1_000_000 && !mode.equals("omitted");
                if (!order.cut || result == GraphPlan.Result.INFEASIBLE || report.fullInfeasibilityProven() ||
                        report.refill() != (paid ? GraphPlan.Result.INCOMPLETE_MODEL : null) ||
                        report.result() != GraphPlan.Result.INCOMPLETE_MODEL || order.owner.latest().originalInfeasible())
                    throw new AssertionError("Restricted proof escaped the local domain " + order.activeBudget().diagnostics());
                if (report.stoppedBy() != PlanningBudget.Limit.SEARCH_LIMIT ||
                        report.lastObservedLimit() != PlanningBudget.Limit.SEARCH_LIMIT)
                    throw new AssertionError("Restricted attempt dropped the child's terminal stop");
                if (paid) {
                    var plan = order.owner.result();
                    if (plan == null || !plan.conditionalPreview() || order.owner.latest().plan() != plan ||
                            !plan.missing().equals(Map.of("raw", 1L)) || result != plan.result())
                        throw new AssertionError("Verified conditional word or its scope lost");
                    PlanVerifier.verify(GraphPlan.ownedRefill(plan, plan.steps(), plan.recipes(), plan.initialExact(),
                            Map.of(), GraphPlan.Result.FEASIBLE_NOT_PROVEN_OPTIMAL, 0));
                } else if (order.owner.result() != null || order.owner.latest().plan() != null) {
                    throw new AssertionError("The proof alone cannot certify a refill");
                }
                if (order.retry && (attempts.primary().fullInfeasibilityProven() ||
                        attempts.primary().stoppedBy() == null || attempts.primary().result() != GraphPlan.Result.SEARCH_LIMIT ||
                        !paid && result != attempts.primary().result()))
                    throw new AssertionError("Retry replaced the original full-model classification");
            }
            if (order.b.reservedBytes() != 0 || order.activeBudget().reservedBytes() != 0) throw new AssertionError("Leaked memory");
        }
    }
}
