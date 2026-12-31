// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

/** Cached pair bits may erase repeated comparisons, never the closure or sleep-set work. */
public final class PartialOrderCacheServiceTest {
    private static final List<SequenceSummary<String>> ACTIONS = List.of(action("R", "T"), action("X", "Y"));

    private static SequenceSummary<String> action(String in, String out) {
        return SequenceSummary.recipe(new GraphRecipe<>(in, in, List.of(new GraphRecipe.Slot<>(in, 1)), Map.of(out, 1L)));
    }

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    private static PlanningBudget budget(long bytes) {
        var b = new PlanningBudget(0, 100_000, 100_000, 0, bytes, () -> false, System::nanoTime);
        b.start();
        b.threadWork();
        return b;
    }

    private static PartialOrder<String> order(int size, PlanningBudget b) {
        return new PartialOrder<>(size, i -> ACTIONS.get(i & 1), b);
    }

    private static void sparse() throws Exception {
        var b = budget(512);
        var worker = Executors.newSingleThreadExecutor();
        try (var table = order(1_000_000, b)) {
            check(table.independent(0, 999_999), "independent pair");
            long actual = b.threadSearchTicks(), service = b.serviceTicks();
            check(actual > 0 && b.reservedBytes() > 0 && b.cacheAccessWork() > 0, "unfunded sparse lookup");
            long work = b.searchWork();
            check(worker.submit(() -> table.independent(999_999, 0)).get(5, TimeUnit.SECONDS), "worker handoff");
            check(b.searchWork() == work && b.serviceTicks() == service, "worker charged owner or recomputed");
            var sleeping = new BitSet();
            sleeping.set(0);
            check(table.after(sleeping, 999_999).equals(sleeping), "wrong sleep set");
            check(b.threadSearchTicks() - actual == PlanningBudget.Operation.SCAN.ticks &&
                    b.serviceTicks() - service == 2 * PlanningBudget.Operation.SCAN.ticks, "sleep scan accounting");
            b.charge(b.remainingWork());
            b.compilationCharge(b.remainingCompilationWork());
            check(table.independent(0, 999_999) && !b.workRejected() && b.cachePreparationWork() == 0,
                    "pair read used a solver or preparation grant");
            b.cancel();
            try {
                table.independent(999_999, 0);
                throw new AssertionError("cancelled hit returned");
            } catch (CancellationException expected) {}
        } finally { worker.shutdownNow(); }
        check(b.reservedBytes() == 0, "sparse leak");
    }

    private static void pairs(int width, int rows, long bytes) {
        var b = budget(bytes);
        try (var table = order(width, b)) {
            // Equal parity actions compete for the only unit of their shared
            // input. Opposite parity actions have completely disjoint ports.
            for (int pass = 0; pass < 2; pass++) {
                long before = b.threadSearchTicks();
                for (int j = width - 1; j > 0; j--) for (int i = Math.min(j, rows) - 1; i >= 0; i--) {
                    boolean got = pass == 0 ? table.independent(i, j) : table.independent(j, i);
                    check(got == (((i ^ j) & 1) != 0), "wrong packed bit");
                }
                check((before == b.threadSearchTicks()) == (pass == 1), "repeated mathematical work");
            }
        }
        check(b.reservedBytes() == 0, "row growth leak");
    }

    private static void pressure() {
        var b = budget(4096);
        try (var table = order(161, b); var owner = b.retained(table)) {
            for (int j = 1; j < 161; j += 32) check(table.independent(0, j), "first query");
            for (int j = 129; j > 1; j -= 32) {
                long need = b.availableBytes() + 1;
                b.reserve(need);
                b.release(need);
                long before = b.threadSearchTicks();
                check(table.independent(0, 1) && before == b.threadSearchTicks(), "old page lost");
            }
            b.reserve(4096);
            b.release(4096);
            check(b.reservedBytes() == 0, "directory not retired");
            long before = b.threadSearchTicks();
            check(table.independent(0, 1) && before < b.threadSearchTicks(), "retired result reused");
        }
        check(b.reservedBytes() == 0, "pressure leak");
    }

    private static void faults() {
        // Empty summaries leave no mathematical callbacks between lookup
        // and insertion. Inject during lookup, assignment, reservation,
        // growth and insertion before an existing row, respectively.
        for (int stop = 0; stop < 5; stop++) {
            var left = new AtomicInteger(Integer.MAX_VALUE);
            var b = new PlanningBudget(1, 1000, 512, () -> false, () -> {
                if (left.getAndDecrement() == 0) throw new IllegalStateException("cache only");
                return 1L;
            });
            try (var table = new PartialOrder<String>(33, i -> SequenceSummary.empty(), b)) {
                check(table.independent(31, 32), "empty diamond");
                left.set(stop);
                check(table.independent(0, 32) && left.get() < 0, "optional fault suppressed result");
                check(table.independent(32, 0) && table.independent(32, 31), "broken page after fault");
            }
            check(b.reservedBytes() == 0, "fault leak");
        }
    }

    private static void interruptions() {
        var left = new AtomicInteger(Integer.MAX_VALUE);
        for (int stop = 0; stop < 64; stop++) {
            var b = new PlanningBudget(0, 100_000, () -> left.getAndDecrement() == 0);
            try (var table = order(64, b)) {
                left.set(stop);
                for (int i = 31; i >= 0; i--) table.independent(i, 63);
                check(left.get() >= 0, "suppressed cancellation");
            } catch (CancellationException expected) {}
            check(b.reservedBytes() == 0, "interrupted expansion leak");
        }
    }

    public static void main(String[] args) throws Exception {
        sparse();
        pairs(33, 1, 352);
        pairs(321, 1, 2800);
        pairs(321, 2, 3000);
        pairs(96, 96, 8192);
        pressure();
        faults();
        interruptions();
    }
}
