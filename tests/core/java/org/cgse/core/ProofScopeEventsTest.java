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
        return new PlanningBudget(0, 1_000_000, compilation, 0, 64L << 20, () -> false, System::nanoTime);
    }

    public static void main(String[] args) throws Exception {
        for (String name : args.length == 0 ? new String[]{"handoff", "natural", "request", "dual", "scope"} : args) {
            switch (name) {
                case "handoff" -> {
                    for (var limit : PlanningStatus.Stop.values()) if (limit.resourceLimit()) {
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
                    b.compilationCharge(1);
                    var work = create(b, GraphMode.ACYCLIC, true);
                    try {
                        check(work.step(), "Natural compilation limit did not terminate");
                        checkLimit(work.result(), PlanningStatus.Stop.SEARCH_LIMIT, GraphMode.ACYCLIC);
                        check(b.lastObservedLimit() == PlanningStatus.Stop.SEARCH_LIMIT, "Did not hit compilation limit");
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
                                check(plan.status().plan() == PlanningStatus.Plan.FUNDED, "Scoped plan claimed optimality");
                                PlanVerifier.verify(plan);
                            } else {
                                check(plan.status().conditionalPreview() && plan.missing().equals(Map.of("raw", 1L)), "Scoped bill " + plan.status());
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
                var cause = new PlanningBudget.Exhausted(PlanningStatus.Stop.TIMEOUT, "primary");
                try { request.limited(cause); throw new AssertionError("Underfunded retry produced a plan"); }
                catch (PlanningBudget.Exhausted error) { check(error == cause, "Primary stop was overwritten"); }
            } else {
                b.compilationCharge(1);
                try (var scheduler = new PlanningScheduler(1, 2, 16, 1_000_000)) {
                    try { scheduler.submit(request, b).get(5, TimeUnit.SECONDS); throw new AssertionError("No compilation cap"); }
                    catch (ExecutionException error) {
                        check(PlanningFailure.status(error).stop() == PlanningStatus.Stop.SEARCH_LIMIT,
                                "Direct request changed compilation stop to " + PlanningFailure.status(error));
                    }
                }
            }
            var report = dual ? request.attempts().fallback() : request.attempts().primary();
            check(report != null && report.mode() == GraphMode.ACYCLIC && !report.status().originalInfeasible()
                    && report.status().preview() == false && report.status().stop() == PlanningStatus.Stop.SEARCH_LIMIT
                    && report.status().stop() == PlanningStatus.Stop.SEARCH_LIMIT
                    && report.lastObservedLimit() == PlanningStatus.Stop.SEARCH_LIMIT, "Wrong stop report " + report);
        } finally { request.close(); }
        check(b.reservedBytes() == 0, "Leaked owner reservation");
    }

    private static void checkLimit(GraphPlan<String> plan, PlanningStatus.Stop limit, GraphMode mode) {
        check(!plan.status().executable() && plan.missingExact().isEmpty() && !plan.status().conditionalPreview() &&
                plan.status().stop() == limit, mode + " " + limit + " -> " + plan.status());
    }

    private static void check(boolean ok, String detail) { if (!ok) throw new AssertionError(detail); }
}
