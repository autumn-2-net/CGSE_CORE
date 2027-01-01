// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;
import java.util.concurrent.*;

/** Restricting the catalog before constructing the request must not switch
 * the physical root policy, particularly when the target is also emitted. */
public final class PrecompiledExternalTest {
    private static PlanningBudget budget() {
        return new PlanningBudget(0, 500_000, 500_000, 8192, 32L<<20, () -> false, System::nanoTime);
    }
    private static GraphCompiler<String> restrict(GraphCompiler<String> full) {
        var b = budget();
        try (var work = full.beginDomain("T", Set.of(), GraphMode.ACYCLIC, b)) {
            while (!work.step()) {}
            return work.result();
        }
    }
    static int bad;
    private static void solve(String label, GraphCompiler<String> compiler, boolean force) throws Exception {
        var b = budget();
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
                if (force && (p.status().executable() || !before.equals(inv))) ++bad;
                if (!force && (!p.status().executable() || !p.patternTimes().isEmpty())) ++bad;
            } catch (ExecutionException x) {
                var reason = PlanningFailure.status(x);
                if (!force || !before.equals(inv) || reason.proof() == PlanningStatus.Proof.INFEASIBLE) ++bad;
            }
        }
        if (b.reservedBytes()!=0) throw new AssertionError("leak");
    }
    public static void main(String[] args) throws Exception {
        var grow = new GraphRecipe<>("grow", "grow", List.of(new GraphRecipe.Slot<>("T", 1)), Map.of("T", 2L));
        var full = new GraphCompiler<>(List.of(grow));
        var cut = restrict(full);
        if (!cut.producers("T").isEmpty() || !cut.hasVerificationProducer("T"))
            throw new AssertionError("expected exactly one physically registered cyclic source");
        solve("nested", full, true);
        solve("already-cut", cut, true);
        solve("no-source", restrict(new GraphCompiler<String>(List.of())), false);
    }
}
