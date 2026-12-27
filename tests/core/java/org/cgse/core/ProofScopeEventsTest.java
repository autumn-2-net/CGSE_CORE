// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

/** Exercise the native continuation and the request owner, including a real graph-compilation limit. */
public final class ProofScopeEventsTest {
    private static final GraphRecipe<String> MAKE = new GraphRecipe<>("make", "make",
            List.of(new GraphRecipe.Slot<>("raw", 1)), Map.of("part", 1L));
    private static PlanningBudget budget(long compilation) {
        return new PlanningBudget(0, 1_000_000, compilation, 0, 64L << 20, () -> false, System::nanoTime, true);
    }

    public static void main(String[] args) throws Exception {
        for (String name : args.length == 0 ? new String[]{"handoff", "natural", "request", "dual", "scope"} : args) {
            switch (name) {
                case "handoff" -> {
                    for (var limit : PlanningBudget.Limit.values()) {
                        for (var mode : GraphMode.values()) {
                            var b = budget(1_000_000);
                            var work = create(b, mode, true);
                            try {
                                checkLimit(work.limited(new PlanningBudget.Exhausted(limit)), limit, mode);
                                check(!work.originalProofComplete(), "Empty handoff proved infeasibility");
                            } finally { work.close(); }
                            check(b.reservedBytes() == 0, "Leaked handoff reservation");
                        }
                    }
                }
                case "natural" -> {
                    var b = budget(1);
                    b.compilationCheck();
                    var work = create(b, GraphMode.ACYCLIC, true);
                    try {
                        check(work.step(), "Natural compilation limit did not terminate");
                        checkLimit(work.result(), PlanningBudget.Limit.SEARCH_LIMIT, GraphMode.ACYCLIC);
                        check(b.lastObservedLimit() == PlanningBudget.Limit.SEARCH_LIMIT, "Did not hit compilation limit");
                        check(!work.originalProofComplete(), "Stopped domain compilation became a proof");
                    } finally { work.close(); }
                    check(b.reservedBytes() == 0, "Leaked natural limit reservation");
                }
                case "request" -> stoppedDomain(false);
                case "dual" -> stoppedDomain(true);
                case "scope" -> {
                    for (boolean funded : new boolean[]{false, true}) {
                        var b = budget(1_000_000);
                        var work = create(b, GraphMode.ACYCLIC, funded);
                        try {
                            while (!work.step()) {}
                            var plan = work.result();
                            if (funded) {
                                check(plan.result() == GraphPlan.Result.FEASIBLE_NOT_PROVEN_OPTIMAL, "Scoped plan claimed optimality");
                                PlanVerifier.verify(plan);
                            } else {
                                check(plan.conditionalPreview() && plan.missing().equals(Map.of("raw", 1L)), "Scoped bill " + plan.result());
                                PlanVerifier.verify(plan.fundedForVerification());
                            }
                            check(!work.originalProofComplete(), "Restricted solve claimed full proof");
                        } finally { work.close(); }
                        check(b.reservedBytes() == 0, "Leaked completion reservation");
                    }
                }
                default -> throw new IllegalArgumentException(name);
            }
            System.out.println(name + " ok");
        }
    }

    private static GraphPlanningWork<String> create(PlanningBudget b, GraphMode mode, boolean funded) {
        return new GraphPlanningWork<>(new GraphCompiler<>(List.of(MAKE)), "part", 1,
                funded ? Map.of("raw", 1L) : Map.of(), Set.of(), Map.of(), true, true, b, mode);
    }

    private static void stoppedDomain(boolean dual) throws Exception {
        var b = budget(1);
        var request = new RequestPlanningWork<>(new GraphCompiler<>(List.of(MAKE)), "part", 1, Map.of("raw", 1L),
                Set.of(), null, true, false, "DEFAULT", CatalystPolicy.MINIMAL, dual, false, b, () -> false, ignored -> {});
        if (!dual) request.graphMode(GraphMode.ACYCLIC);
        try {
            if (dual) {
                // The original failure must survive. Only the second attempt actually exhausts its compiler.
                var cause = new PlanningBudget.Exhausted(PlanningBudget.Limit.TIMEOUT, "primary");
                try { request.limited(cause); throw new AssertionError("Underfunded retry produced a plan"); }
                catch (PlanningBudget.Exhausted error) { check(error == cause, "Primary stop was overwritten"); }
            } else {
                b.compilationCheck();
                try (var scheduler = new PlanningScheduler(1, 2, 16, 1_000_000)) {
                    try { scheduler.submit(request, b).get(5, TimeUnit.SECONDS); throw new AssertionError("No compilation cap"); }
                    catch (ExecutionException error) {
                        check(PlanningFailure.result(error) == GraphPlan.Result.SEARCH_LIMIT,
                                "Direct request changed compilation stop to " + PlanningFailure.result(error));
                    }
                }
            }
            var report = dual ? request.attempts().fallback() : request.attempts().primary();
            check(report != null && report.mode() == GraphMode.ACYCLIC && !report.fullInfeasibilityProven()
                    && report.refill() == null && report.result() == GraphPlan.Result.SEARCH_LIMIT
                    && report.stoppedBy() == PlanningBudget.Limit.SEARCH_LIMIT
                    && report.lastObservedLimit() == PlanningBudget.Limit.SEARCH_LIMIT, "Wrong stop report " + report);
        } finally { request.close(); }
        check(b.reservedBytes() == 0, "Leaked owner reservation");
    }

    private static void checkLimit(GraphPlan<String> plan, PlanningBudget.Limit limit, GraphMode mode) {
        check(!plan.feasible() && plan.missingExact().isEmpty() && !plan.conditionalPreview() &&
                plan.result() == GraphPlan.Result.valueOf(limit.name()), mode + " " + limit + " -> " + plan.result());
    }

    private static void check(boolean ok, String detail) { if (!ok) throw new AssertionError(detail); }
}
