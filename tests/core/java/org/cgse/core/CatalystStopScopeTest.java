// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

/** Stop the account after a proved terminal shortage but before an optional refill. */
public final class CatalystStopScopeTest {
    private static final class Cut implements PlanningScheduler.Work<GraphPlan<String>> {
        final PlanningBudget b = new PlanningBudget(0, 1_000_000, 1_000_000, 0, 64L << 20,
                () -> false, System::nanoTime);
        final RequestPlanningWork<String> owner;
        boolean cut;

        Cut(CatalystPolicy policy, boolean fallback, boolean bounded) {
            var recipe = new GraphRecipe<>("make", "make", List.of(new GraphRecipe.Slot<>("raw", 1)), Map.of("part", 1L));
            owner = new RequestPlanningWork<>(new GraphCompiler<>(List.of(recipe)), "part", 1,
                    Map.of(), Set.of(), null, true, false, "DEFAULT", policy, fallback, bounded, b, () -> false, ignored -> {});
        }

        @Override public boolean advance(PlanningScheduler.Slice slice) {
            boolean done = owner.advance(slice);
            if (!cut && !done && b.diagnostics().contains("order_proven_infeasible;")) {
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
        for (String name : args.length == 0 ? new String[]{"stock", "minimal", "extra", "single", "bounded"} : args) {
            var policy = switch (name) {
                case "minimal" -> CatalystPolicy.MINIMAL;
                case "extra" -> new CatalystPolicy(16, 8);
                case "stock", "single", "bounded" -> CatalystPolicy.STOCK;
                default -> throw new IllegalArgumentException(name);
            };
            boolean bounded = name.equals("bounded");
            var cut = new Cut(policy, !name.equals("single") && !bounded, bounded);
            PlanningStatus actual;
            try (var scheduler = new PlanningScheduler(1, 2, 1, 10_000_000)) {
                try {
                    actual = scheduler.submit(cut, cut.b).get(10, TimeUnit.SECONDS).status();
                } catch (ExecutionException stop) {
                    actual = PlanningFailure.status(stop);
                }
            }
            var reports = cut.owner.attempts();
            var report = reports.primary();
            System.out.println(name + " " + actual + " " + reports);
            if (!cut.cut) throw new AssertionError("No inventory proof boundary " + cut.b.diagnostics());
            if (bounded) {
                if (report.status().originalInfeasible() || actual.proof() == PlanningStatus.Proof.INFEASIBLE)
                    throw new AssertionError("Bounded input transferred a local proof");
            } else if (actual.proof() != PlanningStatus.Proof.INFEASIBLE || !report.status().equals(actual) ||
                    !report.status().originalInfeasible() || report.status().preview() || reports.fallback() != null)
                throw new AssertionError("Full proof lost after interruption " + cut.b.diagnostics());
            if (report.status().stop() != PlanningStatus.Stop.SEARCH_LIMIT ||
                    report.lastObservedLimit() != PlanningStatus.Stop.SEARCH_LIMIT)
                throw new AssertionError("Lost preview stop");
            if (cut.b.reservedBytes() != 0) throw new AssertionError("Reservations leaked");
        }
    }
}
