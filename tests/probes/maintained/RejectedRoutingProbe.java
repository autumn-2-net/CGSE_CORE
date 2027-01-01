// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
// Maintained from RejectedRoutingProbe-8e2b33a7d5a3. The untouched source is in probes/java.
package org.cgse.core;

import java.lang.reflect.*;
import java.math.BigInteger;
import java.util.*;

/** Local white-box continuation fixture; injects a verified but force-rejected candidate at the final gate. */
public final class RejectedRoutingProbe {
    static Object get(Object x, String name) throws Exception {
        var f = x.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return f.get(x);
    }
    static void set(Object x, String name, Object value) throws Exception {
        var f = x.getClass().getDeclaredField(name);
        f.setAccessible(true);
        f.set(x, value);
    }
    static void originalProduction() {
        var b = budget();
        var out = new GraphRecipe<>("out", "out", List.of(new GraphRecipe.Slot<>("C", 1L)), Map.of("A", 1L));
        var main = new GraphRecipe<>("main", "main",
                List.of(new GraphRecipe.Slot<>("A", 1L), new GraphRecipe.Slot<>("cfg", 1L, 1, true)),
                Map.of("C", 3L));
        var plan = new GraphPlan<>("C", 3, false,
                new PlanStep.Sequence(List.of(new PlanStep.Batch("out", 1), new PlanStep.Batch("main", 1))),
                Map.of("out", out, "main", main), Map.of("C", BigInteger.ONE, "cfg", BigInteger.ONE), Map.of(),
                Map.of(), PlanningStatus.funded(), 0, 0);
        try (var replay = PlanVerification.delivery(plan, b, true)) {
            while (!replay.step()) {
            }
            if (!replay.verifiedDelta("C").equals(BigInteger.TWO)
                    || !replay.physicalProduced("C").equals(BigInteger.valueOf(3)))
                throw new AssertionError("physical production or net change");
            try (var proof = new ForceCraftProof<>(plan, replay, Map.of(), b)) {
                while (!proof.step()) {
                }
                if (!proof.proved())
                    throw new AssertionError("valid forced production rejected");
            }
        }
        if (b.reservedBytes() != 0)
            throw new AssertionError("positive control leak");
    }
    static PlanningBudget budget() {
        return new PlanningBudget(0, 2_000_000, 64L << 20, () -> false, System::nanoTime);
    }
    static GraphPlanningWork<String> rejected(PlanningBudget budget) throws Exception {
        var out = new GraphRecipe<>("out", "out", List.of(new GraphRecipe.Slot<>("C", 1L)), Map.of("A", 1L));
        var main = new GraphRecipe<>("main", "main",
                List.of(new GraphRecipe.Slot<>("A", 1L), new GraphRecipe.Slot<>("cfg", 1L, 1, true)),
                Map.of("C", 3L));
        var work = new GraphPlanner<>(new GraphCompiler<>(List.of(out, main)))
                           .begin("C", 4, Map.of("C", 2L, "cfg", 2L), false, true, budget);
        while ((int) get(work, "phase") != 4) {
            if (work.step())
                throw new AssertionError("finished before final gate");
        }
        if (get(work, "best") != null)
            throw new AssertionError("fixture unexpectedly had best");
        // A single push makes three units with net gain two. It can prove a request for
        // three, so exercise a real gross-production shortfall with two already on hand.
        var bad = new GraphPlan<>("C", 4, false,
                new PlanStep.Sequence(List.of(new PlanStep.Batch("out", 1), new PlanStep.Batch("main", 1))),
                Map.of("out", out, "main", main), Map.of("C", BigInteger.TWO, "cfg", BigInteger.ONE), Map.of(),
                Map.of(), PlanningStatus.funded(), 0, 0);
        ((PlanVerification<?>) get(work, "verifying")).close();
        set(work, "candidate", bad);
        set(work, "verifying", PlanVerification.delivery(bad, budget, true));
        set(work, "triedTargetSeedConsumption", true);
        while ((int) get(work, "phase") == 4) {
            if (work.step())
                throw new AssertionError("rejected gate finished whole request");
        }
        var best = (GraphPlan<?>) get(work, "best");
        if (best == null || best.status().executable() || best.status().unresolved() == false
                || !best.missingExact().isEmpty())
            throw new AssertionError("missing/unsafe rejected-candidate placeholder");
        if (get(work, "verified") != null)
            throw new AssertionError("unproductive candidate retained as verified");
        return work;
    }
    public static void main(String[] args) throws Exception {
        originalProduction();
        var budget = budget();
        var work = rejected(budget);
        try {
            while (!work.step()) {
            }
            if (!(boolean) get(work, "allocationAttempted"))
                throw new AssertionError("allocation skipped after rejection");
            var p = work.result();
            if (!p.status().executable())
                throw new AssertionError(
                        "known alternate witness not recovered " + p.status() + " " + budget.diagnostics());
            try (var verified = new PlanVerification<>(p, budget)) {
                while (!verified.step()) {
                }
                if (verified.summary().delta("C").compareTo(BigInteger.valueOf(4)) < 0)
                    throw new AssertionError("allocation returned fake force witness");
            }
            System.out.println("rejected gate recovered " + p.status() + " counts=" + p.patternTimesExact()
                    + " allocation_tried=" + get(work, "allocationAttempted")
                    + " count_tried=" + get(work, "countAttempted"));
        } finally {
            work.close();
        }
        budget = budget();
        work = rejected(budget);
        try {
            var limited = work.limited(new PlanningBudget.Exhausted(PlanningStatus.Stop.SEARCH_LIMIT));
            if (limited.status().executable() || limited.status().stop() != PlanningStatus.Stop.SEARCH_LIMIT)
                throw new AssertionError("placeholder escaped through limited " + limited.status());
            System.out.println("rejected gate limited=" + limited.status() + " (never feasible)");
        } finally {
            work.close();
        }
    }
}
