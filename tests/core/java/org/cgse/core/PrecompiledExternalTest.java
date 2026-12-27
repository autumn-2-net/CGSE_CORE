// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;
import java.util.concurrent.*;

/** Restricting the catalog before constructing the request must not switch
 * the physical root policy, particularly when the target is also emitted. */
public final class PrecompiledExternalTest {
    private static PlanningBudget budget(boolean next) {
        return new PlanningBudget(0, 500_000, 500_000, 8192, 32L<<20, () -> false, System::nanoTime, next);
    }
    private static GraphCompiler<String> restrict(GraphCompiler<String> full, boolean next) {
        var b = budget(next);
        try (var work = full.beginDomain("T", Set.of(), GraphMode.ACYCLIC, b)) {
            while (!work.step()) {}
            return work.result();
        }
    }
    static int bad;
    private static void solve(String label, GraphCompiler<String> compiler, boolean force, boolean next) throws Exception {
        var b = budget(next);
        var inv = Map.of("T", 1L);
        var w = new RequestPlanningWork<>(compiler, "T", 2, inv, Set.of("T"), null, false, false, "REPORT_MISSING_ITEMS",
                CatalystPolicy.MINIMAL, false, false, b, () -> false, r -> {});
        w.graphMode(GraphMode.ACYCLIC);
        // An emitted-only root erases the available target. An omitted real
        // producer does not change that order into an emitted-only request.
        var before = w.availability();
        try (var s = new PlanningScheduler(1, 2, 2048, 2_000_000)) {
            try {
                var p = s.submit(w, b).get(10, TimeUnit.SECONDS);
                if (force && (p.feasible() || !before.equals(inv))) ++bad;
                if (!force && (!p.feasible() || !p.patternTimes().isEmpty())) ++bad;
            } catch (ExecutionException x) {
                var reason = PlanningFailure.result(x);
                if (!force || !before.equals(inv) || reason == GraphPlan.Result.INFEASIBLE) ++bad;
            }
        }
        if (b.reservedBytes()!=0) throw new AssertionError("leak");
    }
    public static void main(String[] args) throws Exception {
        for (boolean next : new boolean[]{true,false}) {
            var grow = new GraphRecipe<>("grow", "grow", List.of(new GraphRecipe.Slot<>("T", 1)), Map.of("T", 2L));
            var full = new GraphCompiler<>(List.of(grow));
            var cut = restrict(full, next);
            if (!cut.producers("T").isEmpty() || !cut.hasVerificationProducer("T"))
                throw new AssertionError("expected exactly one physically registered cyclic source");
            solve("nested", full, true, next);
            solve("already-cut", cut, true, next);
            solve("no-source", restrict(new GraphCompiler<String>(List.of()), next), false, next);
        }
        if (bad!=0) throw new AssertionError("changed root contract: " + bad);
    }
}
