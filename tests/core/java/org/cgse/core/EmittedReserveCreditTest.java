// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.util.*;

import static org.cgse.core.CountProof.Verdict.*;

/** Emitting T may cover final reserves or ordinary delivery. Making S
 * consumes three T, which a forced manufacturer must also replace. */
public final class EmittedReserveCreditTest {
    private static final GraphRecipe<String> MAKE = new GraphRecipe<>("make", "make",
            List.of(new GraphRecipe.Slot<>("R", 1)), Map.of("T", 1L));
    private static final GraphRecipe<String> DRAIN = new GraphRecipe<>("drain", "drain",
            List.of(new GraphRecipe.Slot<>("T", 3)), Map.of("S", 2L));
    private static final long WORK = 1_000_000, BYTES = 48L << 20;

    private static void check(boolean test, Object reason) {
        if (!test) throw new AssertionError(reason);
    }

    private static void run(GraphMode mode, boolean force, boolean make, boolean drain, boolean reserve) {
        var rows = new ArrayList<GraphRecipe<String>>();
        if (drain) rows.add(DRAIN);
        if (make) rows.add(MAKE);
        var compiler = new GraphCompiler<>(rows);
        var stock = Map.of("R", 4L);
        var goals = new LinkedHashMap<String, Long>();
        if (drain) goals.put("S", 1L);
        if (reserve) goals.put("T", 2L);
        var budget = new PlanningBudget(0, WORK, WORK, 8192, BYTES, () -> false, System::nanoTime);
        var target = CapturedProof.fixedTarget(compiler, "T", 1, stock, Set.of("T"), goals, false, force,
                mode, true, WORK, BYTES);
        var task = new GraphPlanningWork<>(compiler, "T", 1, stock, Set.of("T"), goals,
                false, force, budget, mode).missingPreview(true).catalysts(CatalystPolicy.MINIMAL);
        try {
            while (!task.step()) {
                if (force && !make) check(task.latest().plan() == null, task.latest());
                if (mode == GraphMode.ACYCLIC) check(!task.latest().originalInfeasible(), task.latest());
            }
            var p = task.result();
            var x = task.latest();
            check(!budget.diagnostics().contains("failure=java.lang.IllegalStateException"), budget.diagnostics());
            if (force && !make) {
                check(x.plan() == null && x.receipt() == null && p.missingExact().isEmpty(), x);
                check(x.originalInfeasible() == (mode == GraphMode.FULL), x);
                check(p.result() == (mode == GraphMode.FULL ? GraphPlan.Result.INFEASIBLE :
                        GraphPlan.Result.INCOMPLETE_MODEL), p.result());
                return;
            }
            check(p.feasible() && !x.originalInfeasible() && x.receipt() != null, x);
            PlanVerifier.verify(p);
            var replay = CapturedProof.verifyAgainst(x.receipt().certificate(WORK, BYTES), target, WORK, BYTES);
            check(replay.anchored() && replay.execution() == VERIFIED && replay.checked().isEmpty(), replay);
            long t = (reserve ? 2 : 0) + (force ? 0 : drain ? 4 : 1);
            check(p.initial().getOrDefault("T", 0L) == t && p.missingExact().isEmpty(), p.initialExact());
            check(p.patternTimes().getOrDefault("drain", 0L) == (drain ? 1 : 0), p.patternTimes());
            check(p.patternTimes().getOrDefault("make", 0L) == (force ? drain ? 4 : 1 : 0), p.patternTimes());
        } finally {
            task.close();
            check(budget.reservedBytes() == 0 && compiler.cacheMetrics().activeSearches() == 0, "Leaked work");
        }
    }

    public static void main(String[] args) {
        for (var mode : GraphMode.values()) {
            if (args.length > 0 && !args[0].equals(mode.name())) continue;
            for (int m = 0; m < 16; m++)
                run(mode, (m & 1) != 0, (m & 2) != 0, (m & 4) != 0, (m & 8) != 0);
        }
    }
}
