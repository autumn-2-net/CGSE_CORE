// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicReference;

/** A local cover minimum must survive a refused write and never cross residuals. */
public final class CountCoverPriceHandoffTest {
    private static CountCoverPrice price(PlanningBudget b) {
        int[] weights = new int[Long.SIZE];
        Arrays.fill(weights, 1);
        return new CountCoverPrice(weights, new int[Long.SIZE], new long[Long.SIZE], 0, b);
    }

    private static CountCoverPrice.Solution run(PlanningBudget b, CountCoverPrice solver, int grant) {
        var route = new AnytimeQueue.Route(new AnytimeQueue(b).add("price"), null);
        CountCoverPrice.Solution result;
        do {
            long before = b.threadTicks();
            try (var turn = route.enter(grant * PlanningBudget.WORK_SCALE)) {
                result = solver.solve(-1L, Long.SIZE);
            }
            check(b.threadTicks() - before < (grant + 1L) * PlanningBudget.WORK_SCALE, "unsliced pricing");
        } while (result == null);
        check(result.cost() == 0 && result.selected() == -1L, "changed optimum");
        return result;
    }

    private static long measure(int grant, boolean write) {
        var b = new PlanningBudget(0, 10_000, 1, write ? 1 : 0, 4096, () -> false, System::nanoTime);
        var solver = price(b);
        try {
            if (grant == 1) {
                check(solver.solve(-1L, Long.SIZE) == null, "missing suspension");
                try {
                    solver.solve(1L, 1);
                    throw new AssertionError("continued a different group");
                } catch (IllegalStateException expected) {}
            }
            var first = run(b, solver, grant);
            long ticks = b.threadTicks(), service = b.serviceTicks();
            check(first.equals(run(b, solver, grant)), "memo changed witness");
            check(ticks > 0 && b.threadTicks() == (write ? ticks : 2 * ticks) && b.serviceTicks() > service &&
                    (b.cachePreparationWork() > 0) == write && b.compilationWork() == 0, "incorrect ledger");
            return PlanningBudget.units(ticks);
        } finally {
            solver.release();
            check(b.reservedBytes() == 0, "retained minimum");
        }
    }

    private enum Stop { BEFORE, WRITE, RESERVE, CANCEL }

    private static void stop(long paid, Stop when) {
        var current = new AtomicReference<PlanningBudget>();
        var b = new PlanningBudget(1, paid, 1, 1, 4096,
                () -> when == Stop.CANCEL && current.get().searchWork() == paid, () -> {
                    var account = current.get();
                    if (when == Stop.CANCEL || account == null) return 0;
                    boolean stop = switch (when) {
                        case BEFORE -> account.searchWork() == paid - 1;
                        case RESERVE -> account.cachePreparationWork() != 0;
                        default -> account.searchWork() == paid;
                    };
                    return stop ? 10_000_000L : 0;
                });
        current.set(b);
        var solver = price(b);
        try {
            run(b, solver, 1);
            check(when == Stop.WRITE || when == Stop.RESERVE, "early delivery");
            check(b.searchWork() == paid && b.reservedBytes() == 0, "lost price or published memo");
            try {
                solver.solve(1L, 1);
                throw new AssertionError("ignored timeout on new work");
            } catch (PlanningBudget.Exhausted timeout) {
                check(timeout.limit() == PlanningBudget.Limit.TIMEOUT, "wrong stop");
            }
        } catch (CancellationException cancel) {
            check(when == Stop.CANCEL, "unexpected cancellation");
        } catch (PlanningBudget.Exhausted timeout) {
            check(when == Stop.BEFORE && timeout.limit() == PlanningBudget.Limit.TIMEOUT, "revoked minimum");
        } finally {
            solver.release();
            check(b.reservedBytes() == 0, "interruption leak");
        }
    }

    public static void main(String[] args) {
        long paid = measure(4096, false);
        for (boolean write : List.of(false, true))
            check(paid == measure(1, write) && paid == measure(4096, write), "grant or writes changed search");
        for (Stop when : Stop.values()) stop(paid, when);
        System.out.println("CountCoverPriceHandoffTest: PASS");
    }

    private static void check(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }
}
