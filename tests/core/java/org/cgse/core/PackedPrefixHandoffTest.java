// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

/** All four pairs tie on price. AB consumes the inputs of both AC and BD. */
public final class PackedPrefixHandoffTest {
    private static GraphRecipe<String> pair(String keys, long units) {
        var slots = new ArrayList<GraphRecipe.Slot<String>>();
        for (var key : keys.split("")) slots.add(new GraphRecipe.Slot<>(key, 1));
        return new GraphRecipe<>(keys, keys, slots, Map.of("T", units));
    }

    private static void verify(GraphPlan<String> plan, boolean direct) {
        if (plan.status().executable() != direct || plan.status().conditionalPreview() == direct)
            throw new AssertionError("Incorrect owner scope: " + plan.status());
        verifyFunding(plan);
    }

    private static void verifyFunding(GraphPlan<String> plan) {
        var funded = plan.fundedForVerification();
        PlanVerifier.verify(funded);
        PlanVerifier.verifyRuntimeInventory(funded);
        var expected = plan.status().executable() ? Map.of() : Map.of("A", BigInteger.ONE);
        if (!expected.equals(plan.missingExact()))
            throw new AssertionError(plan.status() + " missing " + plan.missingExact());
        for (var key : plan.initialExact().keySet()) {
            var stock = BigInteger.valueOf(STOCK.getOrDefault(key, 0L));
            var gap = plan.initialExact().get(key).subtract(stock).max(BigInteger.ZERO);
            if (!gap.equals(plan.missingExact().getOrDefault(key, BigInteger.ZERO)))
                throw new AssertionError("Incorrect payment for " + key);
        }
    }

    private static final Map<String, Long> STOCK = Map.of("A", 1L, "B", 1L, "C", 1L, "D", 1L);

    private static GraphCompiler<String> compiler() {
        return new GraphCompiler<>(List.of(pair("AB", 1), pair("AC", 1), pair("BD", 1), pair("CDE", 1)));
    }

    private static void run(String mode, boolean preserve) {
        var clock = new AtomicLong();
        var b = new PlanningBudget(1, 1_000_000, 1_000_000, 8192, 512L << 10, () -> false, clock::get);
        var work = new GraphPlanningWork<>(compiler(), "T", 2, STOCK, preserve, true, b);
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
            while (work.latest().plan() == null) if (work.step()) break;
            var paid = work.latest().plan();
            if (paid == null) throw new AssertionError("No verified witness");
            verify(paid, paid.status().executable());
            if (!paid.status().executable() && paid.refillOptimality() != null) throw new AssertionError("Provisional loan marked optimal");
            if (mode.equals("resume") && !paid.status().executable()) {
                long mark = b.searchWork();
                do {
                    if (work.step()) break;
                } while (b.searchWork() == mark);
                paid = work.latest().plan();
                if (!paid.status().executable() && b.reservedBytes() <= 0) throw new AssertionError("Uncharged pending plan");
            }
            if (mode.equals("memory")) {
                held = b.availableBytes();
                b.reserve(held);
            }
            var cause = switch (mode) {
                case "memory" -> PlanningStatus.Stop.MEMORY_LIMIT;
                case "handoff" -> PlanningStatus.Stop.TIMEOUT;
                default -> PlanningStatus.Stop.SEARCH_LIMIT;
            };
            var limit = SupportRetentionTest.exhaust(b, clock, cause);
            long before = b.nodes();
            var plan = work.limited(limit);
            if (before != b.nodes() || work.originalProofComplete()) throw new AssertionError("Promoted local bill");
            verify(plan, paid.status().executable());
        } finally {
            work.close();
            b.release(held);
            if (b.reservedBytes() != 0) throw new AssertionError("Leaked " + b.reservedBytes());
        }
    }

    private static void allocation(boolean preserve) {
        var b = new PlanningBudget(0, 1_000_000, 1_000_000, 8192, 512L << 10, () -> false, System::nanoTime);
        try (var search = new SeriesBatchAllocation<>(compiler(), "T", 2, STOCK, Map.of(), Set.of(), true, preserve, b, System.nanoTime())) {
            search.allowBill();
            while (!search.step()) {}
            var paid = search.result();
            if (paid == null || !paid.status().executable() && (!search.directBill() || search.minimumShortfall()))
                throw new AssertionError("Invalid packed receipt or false optimum");
            verifyFunding(paid);
        }
        if (b.reservedBytes() != 0) throw new AssertionError("Allocation leaked");
    }

    public static void main(String[] args) {
        allocation(false);
        allocation(true);
        if (args.length == 0) args = "handoff compare resume memory whole disabled".split(" ");
        for (var mode : args) {
            run(mode, false);
            run(mode, true);
        }
    }
}
