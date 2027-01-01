// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/** Stop after the rotated program has been checked, even if an option comparison is pending. */
public final class RefillPeriodHandoffTest {
    private static final String EMPTY = "empty", FULL = "filled", TARGET = "target";
    private static final long AMOUNT = 1000;
    private static final Map<String, BigInteger> OPENING = Map.of(EMPTY, BigInteger.TWO);

    private static void require(boolean ok, Object detail) {
        if (!ok) throw new AssertionError(detail);
    }

    private static GraphPlan<String> option(GraphPlan<String> head, Map<String, BigInteger> bill) {
        if (head == null || bill.equals(head.missingExact())) return head;
        for (var option : head.alternatives()) if (bill.equals(option.missingExact())) return option;
        return null;
    }

    private static void check(GraphPlan<String> head, Map<String, BigInteger> bill) {
        var plan = option(head, bill);
        require(plan != null, "Lost executable startup " + bill);
        require(plan.initialExact().equals(OPENING) && plan.amount() == AMOUNT && !plan.status().executable(), plan.steps());
        // The two stages conserve the container count and the first delivery
        // needs two filled containers. This exact bill reaches the lower bound.
        var funded = plan.fundedForVerification();
        PlanVerifier.verify(funded);
        PlanVerifier.verifyRuntimeInventory(funded);
    }

    private static void run(PlanningStatus.Stop limit, boolean preserve, long stocked, boolean reverse) {
        var fill = new GraphRecipe<>("fill", "fill", List.of(new GraphRecipe.Slot<>(EMPTY, 1)), Map.of(FULL, 1L));
        var use = new GraphRecipe<>("use", "use", List.of(new GraphRecipe.Slot<>(FULL, 2)),
                Map.of(TARGET, 1L, EMPTY, 2L));
        var clock = new AtomicLong();
        var budget = new PlanningBudget(1, 30000, 30000, 8192, 32L << 20, () -> false, clock::get);
        var stock = stocked == 0 ? Map.<String, Long>of() : Map.of(EMPTY, stocked);
        var bill = Map.of(EMPTY, BigInteger.valueOf(2 - stocked));
        var work = new GraphPlanner<>(new GraphCompiler<>(reverse ? List.of(use, fill) : List.of(fill, use)))
                .begin(TARGET, AMOUNT, stock, preserve, true, budget);
        long held = 0, revision = 0;
        boolean seen = false;
        try {
            while (!work.step()) {
                var snapshot = work.latest();
                if (snapshot.revision() == revision) continue;
                revision = snapshot.revision();
                // Zero stock also allows buying two filled containers. The
                // empty-container startup may be an alternative.
                if (!seen && option(snapshot.plan(), bill) == null) continue;
                seen = true;
                check(snapshot.plan(), bill);
                if (limit == null) continue;
                try {
                    switch (limit) {
                        case SEARCH_LIMIT -> budget.charge(budget.remainingWork());
                        case TIMEOUT -> clock.set(2_000_000);
                        case MEMORY_LIMIT -> {
                            held = budget.availableBytes();
                            budget.reserve(held);
                            budget.reserve(1);
                        }
                        default -> throw new AssertionError(limit);
                    }
                    budget.charge(1);
                    throw new AssertionError("Expected " + limit);
                } catch (PlanningBudget.Exhausted stop) {
                    require(stop.limit() == limit, stop);
                    long before = budget.searchWork();
                    check(work.limited(stop), bill);
                    check(work.limited(stop), bill);
                    check(work.latest().plan(), bill);
                    require(before == budget.searchWork(), "Work charged after stop");
                    return;
                }
            }
            // A planner which commits the result in the same step has no handoff gap.
            check(work.result(), bill);
        } finally {
            budget.release(held);
            work.close();
            require(budget.reservedBytes() == 0, budget.reservedBytes());
        }
    }

    public static void main(String[] args) {
        for (boolean preserve : List.of(true, false)) for (boolean reverse : List.of(true, false))
            for (long stock : List.of(0L, 1L)) {
                run(null, preserve, stock, reverse);
                for (var stop : List.of(PlanningStatus.Stop.SEARCH_LIMIT, PlanningStatus.Stop.TIMEOUT,
                        PlanningStatus.Stop.MEMORY_LIMIT)) run(stop, preserve, stock, reverse);
            }
    }
}
