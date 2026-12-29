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

    // Observation only. Never inject a result, phase, or verification flag.
    private static Object read(Object owner, String name) throws ReflectiveOperationException {
        if (owner == null) return null;
        var field = owner.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(owner);
    }

    private static boolean ready(GraphPlanningWork<String> work) throws ReflectiveOperationException {
        var published = work.latest().plan();
        if (published != null && OPENING.equals(published.missingExact())) return true;
        var periods = read(read(work, "missingExpansion"), "periods");
        var check = (RefillWitnessCheck<?>) read(periods, "check");
        if (check == null || !check.accepted()) return false;
        var paid = ((AllocationSearch.Candidate<?>) read(periods, "assembly")).plan;
        return paid.netProductionVerified() && OPENING.equals(paid.missingExact());
    }

    private static void check(GraphPlan<String> plan) {
        require(OPENING.equals(plan.missingExact()), plan.result() + " " + plan.missingExact());
        require(plan.initialExact().equals(OPENING) && plan.amount() == AMOUNT && !plan.feasible(), plan.steps());
        // The two stages conserve the container count and the first delivery
        // needs two filled containers. This exact bill reaches the lower bound.
        var funded = plan.fundedForVerification();
        PlanVerifier.verify(funded);
        PlanVerifier.verifyRuntimeInventory(funded);
    }

    private static void run(PlanningBudget.Limit limit, boolean preserve) throws Exception {
        var fill = new GraphRecipe<>("fill", "fill", List.of(new GraphRecipe.Slot<>(EMPTY, 1)), Map.of(FULL, 1L));
        var use = new GraphRecipe<>("use", "use", List.of(new GraphRecipe.Slot<>(FULL, 2)),
                Map.of(TARGET, 1L, EMPTY, 2L));
        var clock = new AtomicLong();
        var budget = new PlanningBudget(1, 30000, 30000, 8192, 32L << 20, () -> false, clock::get);
        var work = new GraphPlanner<>(new GraphCompiler<>(List.of(fill, use)))
                .begin(TARGET, AMOUNT, Map.of(), preserve, true, budget);
        long held = 0;
        try {
            while (!work.step()) {
                if (!ready(work)) continue;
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
                    budget.check();
                    throw new AssertionError("Expected " + limit);
                } catch (PlanningBudget.Exhausted stop) {
                    require(stop.limit() == limit, stop);
                    long before = budget.searchWork();
                    check(work.limited(stop));
                    check(work.limited(stop));
                    require(before == budget.searchWork(), "Work charged after stop");
                    return;
                }
            }
            // A planner which commits the result in the same step has no handoff gap.
            check(work.result());
        } finally {
            budget.release(held);
            work.close();
            require(budget.reservedBytes() == 0, budget.reservedBytes());
        }
    }

    public static void main(String[] args) throws Exception {
        for (var stop : List.of(PlanningBudget.Limit.SEARCH_LIMIT, PlanningBudget.Limit.TIMEOUT,
                PlanningBudget.Limit.MEMORY_LIMIT))
            for (boolean preserve : List.of(true, false)) run(stop, preserve);
    }
}
