// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/** A refused primitive reports the attempted cost but performs none of its operations. */
public final class WorkLedgerServiceTest {
    private static final int SCALE = PlanningBudget.WORK_SCALE;

    public static void main(String[] args) throws Exception {
        for (String path : args.length == 0 ? new String[]{"capacity", "nested", "fork"} : args)
            for (boolean build : new boolean[]{false, true}) switch (path) {
                case "capacity" -> capacity(build);
                case "nested" -> nested(build);
                case "fork" -> fork(build);
                default -> throw new IllegalArgumentException(path);
            }
    }

    private static void debit(PlanningBudget budget, boolean build, long work) {
        if (build) budget.compilationCharge(work);
        else budget.charge(work);
    }

    private static void refuse(PlanningBudget budget, boolean build) {
        try {
            debit(budget, build, 64);
            throw new AssertionError("Expected rejected primitive");
        } catch (PlanningBudget.Exhausted limit) {
            if (limit.limit() != PlanningStatus.Stop.SEARCH_LIMIT) throw limit;
        }
    }

    private static void capacity(boolean build) {
        var budget = new PlanningBudget(0, Long.MAX_VALUE, () -> false);
        long whole = Long.MAX_VALUE / SCALE;
        debit(budget, build, whole - 1);
        for (int left = 1; left >= 0; left--) {
            long room = build ? budget.remainingCompilationWork() : budget.remainingWork();
            if (room != left) throw new AssertionError("Unrepresentable grant " + room + " expected " + left);
            if (left != 0) debit(budget, build, 1);
        }
        // Even when a whole unit cannot be represented, three scans still fit.
        for (int i = 0; i < 3; i++) {
            if (build) budget.compilationScan();
            else budget.operation(PlanningBudget.Operation.SCAN, 0);
        }
        refuse(budget, build);
        var report = budget.algorithmMetrics();
        if (budget.admittedTicks(build) != whole * SCALE + 12 ||
                (build ? report.refusedCompilationTicks() : report.refusedSearchTicks()) != 3)
            throw new AssertionError("Lost the final fractional debit " + report);
    }

    private static void nested(boolean build) {
        var budget = new PlanningBudget(0, 8, () -> false);
        budget.enableAlgorithmMetrics();
        var owner = new AnytimeQueue(budget);
        var leaf = new AnytimeQueue(budget);
        owner.add(0, "parent", 8L * SCALE, 0);
        leaf.add(1, "leaf");
        try (var parent = owner.select().begin(); var turn = leaf.select().begin()) {
            budget.operation(PlanningBudget.Operation.SCAN, 0);
            budget.compilationScan();
            budget.dispatch();
            budget.refillVisit();
            budget.relay();
            refuse(budget, build);
            if (turn.yielded()) throw new AssertionError("Refusal exhausted the computational turn");
        }
        var report = budget.algorithmMetrics();
        var parent = report.algorithms().get("parent");
        var child = report.algorithms().get("leaf");
        if (child.admittedSearchTicks() != 4 || child.admittedCompilationTicks() != 4 ||
                (build ? child.refusedCompilationTicks() : child.refusedSearchTicks()) != 64L * SCALE ||
                child.serviceTicks() != 8 + 2 * SCALE || parent.serviceTicks() != child.serviceTicks() ||
                child.auxiliaryTicks() != 2L * SCALE || child.relayTicks() != SCALE ||
                report.unassignedSearchTicks() != 0 || report.unassignedCompilationTicks() != 0 ||
                parent.searchTicks() != 0 || parent.compilationTicks() != 0 ||
                budget.threadTicks() != 8 + 64L * SCALE || budget.serviceTicks() != 8 + 3L * SCALE)
            throw new AssertionError("Inconsistent charge " + report);
    }

    private static void fork(boolean build) throws Exception {
        var budget = new PlanningBudget(0, 8, () -> false);
        var next = new PlanningBudget(0, 8, () -> false);
        var order = new PlanningScheduler.Work<Long>() {
            CompletableFuture<?> wave;
            @Override public boolean advance(PlanningScheduler.Slice slice) {
                if (wave == null) {
                    budget.charge(1);
                    wave = slice.fork(build ? PlanningBudget.Phase.BUILD : PlanningBudget.Phase.SOLVE,
                            List.of(() -> {
                                debit(budget, build, 1);
                                refuse(budget, build);
                                return 1;
                            }));
                    return false;
                }
                wave.join();
                var resumed = slice.withBudget(next);
                while (resumed.nextUncharged()) next.charge(1);
                return true;
            }
            @Override public CompletableFuture<?> waitingFor() { return wave; }
            @Override public Long result() { return next.searchWork(); }
        };
        try (var scheduler = new PlanningScheduler(1, 1, 8, Long.MAX_VALUE)) {
            var paid = scheduler.submit(order, budget).get(5, TimeUnit.SECONDS);
            if (paid != 6 || budget.nodes() != 66)
                throw new AssertionError("Expected 8 - 1 coordinator - 1 child, got " + paid);
        }
    }
}
