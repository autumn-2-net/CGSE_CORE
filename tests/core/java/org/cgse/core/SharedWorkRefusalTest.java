// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.List;
import java.util.Map;
import java.util.Set;

public final class SharedWorkRefusalTest {
    private static final long ROOM = 100_000;

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static GraphCompiler<String> coating() {
        var coat = new GraphRecipe<>("coat", "coat", List.of(new GraphRecipe.Slot<>("mix", 2)),
                Map.of("mix", 2L, "item", 1L));
        var make = new GraphRecipe<>("make", "make", List.of(new GraphRecipe.Slot<>("ore", 1)),
                Map.of("mix", 1L));
        return new GraphCompiler<>(List.of(coat, make));
    }

    private static PlanningBudget budget(long search, long compile) {
        return new PlanningBudget(0, search, compile, 8192, 8L << 20, () -> false, System::nanoTime);
    }

    // A two-unit bath returns physically after every coat. One unit of ore
    // cannot fund the bath. The second ore would fund all seven coats.
    private static void compilationStop() {
        var account = budget(ROOM, ROOM);
        var compiler = coating();
        var work = new GraphPlanningWork<>(compiler, "item", 7, Map.of("ore", 1L), true, true, account);
        boolean crossed = false;
        try {
            while (!work.step()) {
                if (!crossed && compiler.cacheMetrics().activeSearches() > 1) {
                    // Another task can spend the rest of a shared account.
                    account.compilationCharge(account.remainingCompilationWork());
                    crossed = true;
                }
            }
            require(crossed, "fixture did not reach the nested order");
            require(account.compilationWork() == ROOM + 1, "second compilation refusal");
            require(work.result().result() == GraphPlan.Result.SEARCH_LIMIT, "lost shared stop");
            require(work.latest().plan() == null && !work.latest().originalInfeasible(),
                    "a child cannot publish a proof or a plan for this request");
        } finally {
            work.close();
        }
        require(account.reservedBytes() == 0 && compiler.cacheMetrics().activeSearches() == 0, "nested leak");
    }

    private static void retainPaidBill() {
        var account = budget(ROOM, ROOM);
        var work = new RequestPlanningWork<>(coating(), "item", 7, Map.of("ore", 1L),
                Set.of(), null, true, true, "ordinary", new CatalystPolicy(3, 2),
                false, false, account, () -> false, report -> {});
        GraphPlan<String> paid = null;
        try {
            while (!work.advance(null)) {
                if (paid != null || work.latest().plan() == null) continue;
                paid = work.latest().plan();
                account.charge(account.remainingWork());
            }
            require(paid != null && !paid.missingExact().isEmpty(), "expected a verified refill");
            var retained = work.result();
            require(retained == work.latest().plan() && retained.steps().equals(paid.steps()) &&
                    retained.missingExact().equals(paid.missingExact()), "lost paid receipt");
            require(account.searchWork() == ROOM + 1, "a paid preview cannot reopen a refused account");
        } finally {
            work.close();
        }
        require(account.reservedBytes() == 0, "receipt leak");
    }

    private static void localStopsAreNotDebits() {
        var account = budget(1, 1);
        int one = account.operation(PlanningBudget.Operation.SCAN, 0);
        try {
            account.requireSearchRoom();
            throw new AssertionError("expected an integral turn to be denied");
        } catch (PlanningBudget.Exhausted stop) {
            require(stop.limit() == PlanningBudget.Limit.SEARCH_LIMIT, "wrong local stop");
        }
        account.exhausted(PlanningBudget.Limit.GRAPH_LIMIT, "local source frontier");
        account.operation(PlanningBudget.Operation.SCAN, 0);
        require(account.searchTicks() == 2L * one, "failed to use affordable fractional work");
        account.compilationCheck();
        try {
            account.check();
            throw new AssertionError("expected a cumulative stop");
        } catch (PlanningBudget.Exhausted stop) {
            var other = account.independentSolve(() -> false);
            other.check();
            other.compilationCheck();
            require(other.searchWork() == 1 && other.compilationWork() == 1, "stop crossed independent solves");
        }
    }

    public static void main(String[] args) {
        localStopsAreNotDebits();
        retainPaidBill();
        compilationStop();
    }
}
