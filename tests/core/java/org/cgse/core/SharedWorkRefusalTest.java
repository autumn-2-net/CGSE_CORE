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
    private static void compilationStop(boolean preview) {
        var account = budget(ROOM, ROOM);
        var compiler = coating();
        var work = new GraphPlanningWork<>(compiler, "item", 7, Map.of("ore", 1L), true, true, account).missingPreview(preview);
        boolean crossed = false;
        GraphPlan<String> receipt = null;
        try {
            while (!work.step()) {
                if (!crossed && account.compilationWork() > 0) {
                    // Another task can spend the rest of a shared account.
                    receipt = work.latest().plan();
                    account.compilationCharge(account.remainingCompilationWork());
                    crossed = true;
                }
            }
            require(crossed, "fixture did not start compilation");
            require(account.compilationWork() == ROOM + 1, "second compilation refusal");
            var answer = work.result();
            require(account.workRejected() && !work.latest().status().originalInfeasible(), "lost or widened shared refusal");
            if (receipt == null) {
                require(answer.status().stop() == PlanningStatus.Stop.SEARCH_LIMIT && work.latest().plan() == null,
                        "nested receipt cannot escape to an unpaid parent");
            } else {
                require(preview && receipt.status().conditionalPreview() && answer.status().conditionalPreview() &&
                        answer.target().equals("item") && answer.amount() == 7 &&
                        answer.missingExact().equals(receipt.missingExact()) && answer.steps().equals(receipt.steps()),
                        "a nested refusal displaced a verified parent bill");
                PlanVerifier.verify(answer.fundedForVerification());
            }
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
            require(stop.limit() == PlanningStatus.Stop.SEARCH_LIMIT, "wrong local stop");
        }
        account.exhausted(PlanningStatus.Stop.GRAPH_LIMIT, "local source frontier");
        account.operation(PlanningBudget.Operation.SCAN, 0);
        require(account.searchTicks() == 2L * one, "failed to use affordable fractional work");
        account.compilationCharge(1);
        try {
            account.charge(1);
            throw new AssertionError("expected a cumulative stop");
        } catch (PlanningBudget.Exhausted stop) {
            var other = account.independentSolve(() -> false);
            other.charge(1);
            other.compilationCharge(1);
            require(other.searchWork() == 1 && other.compilationWork() == 1, "stop crossed independent solves");
        }
    }

    public static void main(String[] args) {
        localStopsAreNotDebits();
        retainPaidBill();
        compilationStop(false);
        compilationStop(true);
    }
}
