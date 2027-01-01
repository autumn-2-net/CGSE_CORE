// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;

/** Public reuse + changed obligation + quantity reduction + attempt status, without reflective cuts. */
public final class RequestReceiptMatrixTest {
    enum Route { FULL, ACYCLIC, RECOVERY }

    private static GraphCompiler<String> compiler(long rawPerBatch) {
        var make = new GraphRecipe<>("m", "same-binding", List.of(
                new GraphRecipe.Slot<>("raw", rawPerBatch)), Map.of("T", 1L));
        return new GraphCompiler<>(List.of(make));
    }

    private static RequestPlanningWork.ReuseCandidate<String> trial(GraphCompiler<String> compiler,
            long unit, long raw, boolean cache, Route route, boolean bounded, boolean reduce,
            RequestPlanningWork.ReuseCandidate<String> old) {
        var b = new PlanningBudget(0, 1_000_000, 1_000_000, cache ? 8192 : 0, 32L << 20,
                () -> false, System::nanoTime);
        var stock = raw == 0 ? Map.<String, Long>of() : Map.of("raw", raw);
        var r = new RequestPlanningWork<>(compiler, "T", 3, stock, Set.of(), null,
                false, reduce, "DEFAULT", CatalystPolicy.MINIMAL, true, bounded, b, () -> false, ignored -> {});
        if (route == Route.ACYCLIC) r.graphMode(GraphMode.ACYCLIC);
        if (old != null) r.reuseCandidate(old);
        String label = "cache=" + cache + " route=" + route + " bounded=" + bounded + " reduce=" + reduce +
                " raw=" + raw + " unit=" + unit + " supplied=" + (old != null);
        try {
            if (route == Route.RECOVERY) r.limited(new PlanningBudget.Exhausted(PlanningStatus.Stop.SEARCH_LIMIT));
            else while (!r.advance(null)) { }
            var p = r.result();
            var attempts = r.attempts();
            var a = route == Route.RECOVERY ? attempts.fallback() : attempts.primary();
            boolean restricted = bounded || route != Route.FULL;
            long possible = raw / unit;
            boolean paid = possible >= 3 || reduce && possible > 0;
            // Only the lower bound on returned quantity follows from craftLess.
            // A completed restricted search may stop when another tested quantity is undecided.
            if (paid != p.status().executable() || p.amount() < 1 || p.amount() > 3 ||
                    (paid && p.amount() > possible) || (!paid || possible >= 3) && p.amount() != 3)
                throw new AssertionError("quantity " + label + " " + p.amount() + " " + p.status());
            long need = unit * p.amount();
            if (!p.patternTimes().equals(Map.of("m", p.amount())) || !p.initial().equals(Map.of("raw", need)) ||
                    !p.missing().equals(paid ? Map.of() : Map.of("raw", need - raw)))
                throw new AssertionError("stale binding or inventory " + label + " " + p.initial() + " " + p.missing());
            PlanVerifier.verify(paid ? p : p.fundedForVerification());
            if (a == null || !a.status().equals(p.status()) || a.status().preview() == paid ||
                    a.status().originalInfeasible() != (!restricted && possible < 3) ||
                    p.status().conditionalPreview() != (!paid && restricted))
                throw new AssertionError("scope " + label + " " + attempts + " " + p.status());
            if (restricted && p.seedOptimality() != null || paid && p.status().plan() !=
                    (p.amount() < 3 ? PlanningStatus.Plan.PARTIAL : PlanningStatus.Plan.FUNDED))
                throw new AssertionError("objective overclaim " + label);
            if (r.fallbackMode() != (route == Route.RECOVERY) ||
                    (attempts.fallback() != null) != (route == Route.RECOVERY) || route == Route.RECOVERY &&
                    (attempts.primary().status().originalInfeasible() || attempts.primary().status().stop() != PlanningStatus.Stop.SEARCH_LIMIT ||
                            attempts.primary().status().preview()))
                throw new AssertionError("attempt mix " + label + " " + attempts);
            if (r.limited(new PlanningBudget.Exhausted(PlanningStatus.Stop.TIMEOUT)) != p ||
                    !r.advance(null) || !attempts.equals(r.attempts()))
                throw new AssertionError("second publication " + label);
            var handle = r.reuseCandidate();
            if ((!paid || p.amount() < 3) && handle != null) throw new AssertionError("unpaid handle " + label);
            return handle;
        } finally {
            var active = r.activeBudget();
            r.close();
            if (b.reservedBytes() != 0 || active.reservedBytes() != 0 || compiler.cacheMetrics().activeSearches() != 0)
                throw new AssertionError("leaked " + label);
        }
    }

    public static void main(String[] args) {
        int runs = 0;
        for (var cache : new boolean[]{false, true}) for (var bounded : new boolean[]{false, true})
            for (var reduce : new boolean[]{false, true}) {
                var c = compiler(1);
                var changed = compiler(2);
                var paid = trial(c, 1, 3, cache, Route.FULL, bounded, reduce, null);
                runs++;
                if (paid == null && !bounded) throw new AssertionError("complete handle");
                for (var route : Route.values()) {
                    for (long raw : new long[]{3, 2, 0, 3}) {
                        trial(c, 1, raw, cache, route, bounded, reduce, paid);
                        runs++;
                    }
                    // Rebinding changes the full-order deficit and the affordable partial quantity.
                    trial(changed, 2, 3, cache, route, bounded, reduce, paid);
                    runs++;
                }
            }
        if (runs != 128) throw new AssertionError("missing route coverage " + runs);
    }
}
