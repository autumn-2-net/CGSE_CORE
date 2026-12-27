// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** All four pairs tie on price. AB consumes the inputs of both AC and BD. */
public final class PackedPrefixHandoffTest {
    private static GraphRecipe<String> pair(String keys, long units) {
        var slots = new ArrayList<GraphRecipe.Slot<String>>();
        for (var key : keys.split("")) slots.add(new GraphRecipe.Slot<>(key, 1));
        return new GraphRecipe<>(keys, keys, slots, Map.of("T", units));
    }

    private static Object field(Object o, String name) throws Exception {
        var f = o.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return f.get(o);
    }

    private static PlanningBudget budget() {
        return new PlanningBudget(0, 1_000_000, 1_000_000, 8192, 512L << 10, () -> false, System::nanoTime, true);
    }

    private static void verify(GraphPlan<String> plan, boolean direct) {
        PlanVerifier.verify(plan.fundedForVerification());
        var expected = direct ? Map.of() : Map.of("A", BigInteger.ONE);
        if (plan.feasible() != direct || !expected.equals(plan.missingExact()) ||
                plan.conditionalPreview() == direct)
            throw new AssertionError(plan.result() + " missing " + plan.missingExact());
        for (var key : plan.initialExact().keySet())
            if (plan.initialExact().get(key).compareTo(BigInteger.ONE.add(
                    plan.missingExact().getOrDefault(key, BigInteger.ZERO))) > 0)
                throw new AssertionError("Double spending " + key);
    }

    private static void run(String mode, boolean preserve) throws Exception {
        var stock = PlanningInventory.snapshot(Map.of("A", 1L, "B", 1L, "C", 1L, "D", 1L));
        var rules = List.of(pair("AB", 1), pair("AC", 1), pair("BD", 1), pair("CDE", 1));
        var compiler = new GraphCompiler<>(rules);
        var b = budget();
        var work = new GraphPlanningWork<>(compiler, "T", 2, stock, preserve, true, b);
        boolean complete = mode.equals("whole");
        boolean disabled = mode.equals("disabled");
        if (disabled) work.missingPreview(false);
        long held = 0;
        try {
            if (complete || disabled) {
                while (!work.step()) {}
                verify(work.result(), true);
                if (work.originalProofComplete()) throw new AssertionError("False global contradiction");
                return;
            }
            while (field(work, "series") == null)
                if (work.step()) throw new AssertionError("Skipped packed prefixes " + b.diagnostics());
            var series = (SeriesBatchAllocation<?>) field(work, "series");
            while (!series.step()) {}
            if (series.result() == null || series.minimumShortfall())
                throw new AssertionError("Expected a provisional material bill");
            if (!mode.equals("handoff") && work.step()) throw new AssertionError("Optimization stopped");
            if (mode.equals("resume")) {
                while (field(work, "series") != null)
                    if (work.step()) throw new AssertionError("Stock search skipped");
                if (b.reservedBytes() <= 0) throw new AssertionError("Uncharged pending plan");
            }
            if (mode.equals("memory")) {
                held = b.availableBytes();
                b.reserve(held);
            }
            long before = b.nodes();
            var limit = mode.equals("memory") ? PlanningBudget.Limit.MEMORY_LIMIT :
                    mode.equals("handoff") ? PlanningBudget.Limit.TIMEOUT : PlanningBudget.Limit.SEARCH_LIMIT;
            var plan = work.limited(new PlanningBudget.Exhausted(limit));
            if (before != b.nodes() || work.originalProofComplete()) throw new AssertionError("Promoted local bill");
            verify(plan, false);
        } finally {
            work.close();
            b.release(held);
            if (b.reservedBytes() != 0) throw new AssertionError("Leaked " + b.reservedBytes());
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 0) args = "handoff compare resume memory whole disabled".split(" ");
        for (var mode : args) {
            run(mode, false);
            run(mode, true);
        }
    }
}
