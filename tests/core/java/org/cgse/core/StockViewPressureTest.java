// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;
import java.util.concurrent.*;

/** Pressure is an actual reservation shortfall, never a fixed amount of free space. */
public final class StockViewPressureTest {
    private static void check(boolean ok, String why) {
        if (!ok) throw new AssertionError(why);
    }

    private static GraphCompiler<Integer> chain(int length) {
        var rows = new ArrayList<GraphRecipe<Integer>>();
        for (int i = 1; i <= length; i++)
            rows.add(new GraphRecipe<>("r" + i, "r" + i, List.of(new GraphRecipe.Slot<>(i - 1, 1)), Map.of(i, 1L)));
        return new GraphCompiler<>(rows);
    }

    private static void pressure(boolean global, boolean migrate, ExecutorService worker) throws Exception {
        long cap = 4L << 20;
        var pool = new PlanningMemory(global ? cap : cap * 2);
        var b = new PlanningBudget(0, 2000, 100_000, 8192, cap, () -> false, System::nanoTime).memory(pool);
        var rival = new PlanningBudget(0, 100, cap, () -> false, System::nanoTime).memory(pool);
        var stock = Map.of(0, 1L, 64, 7L);
        try (var p = new GraphStockViewPortfolio<>(chain(64), 64, 1, stock, Set.of(), Map.of(), Set.of(),
                false, true, CatalystPolicy.STOCK, b, System.nanoTime())) {
            while (b.compilationWork() == 0)
                check(!p.step(), "Compiler finished without charging preparation");
            check(p.result() == null, "expected a live turn");
            long paid = p.searchWork();
            long held = b.reservedBytes();
            long fill = b.availableBytes() - 31;
            var owner = global ? rival : b;
            owner.reserve(fill);
            try (var scope = b.retained(p)) {
                b.reserve(31);
                b.release(31);
                check(p.result() == null && b.availableBytes() == 31, "preempted with space to spare");
                check(!b.tryReserveSpare(32) && !b.tryReserve(32), "sample reclaimed a live round");
                check(!worker.submit(() -> b.tryReserve(32)).get(), "another worker took the lease");
                check(b.availableBytes() == 31, "wrong worker closed the stock view");
                try {
                    b.reserve(cap + 1);
                    throw new AssertionError("impossible request");
                } catch (PlanningBudget.Exhausted expected) {
                    check(expected.limit() == PlanningStatus.Stop.MEMORY_LIMIT, "wrong limit");
                }
                check(b.availableBytes() == 31, "futile eviction for impossible request");
                b.reserve(32);
                b.release(32);
                check(b.availableBytes() > 31 && p.result() == null, "one-byte shortage lost entire continuation");
                check(p.searchWork() == paid, "rebased the clock");
            } finally {
                owner.release(fill);
            }
            check(b.reservedBytes() > 0 && b.reservedBytes() < held, "missing checkpoint");
            Runnable resume = () -> {
                while (!p.step()) {}
            };
            if (migrate) worker.submit(resume).get();
            else resume.run();
            var plan = p.result();
            check(plan != null && plan.status().executable() && plan.patternTimes().size() == 64, "lost forced chain");
            PlanVerifier.verify(plan);
            check(plan.initial().getOrDefault(0, 0L) == 1L, "wrong opening");
            p.feedback(CandidateFeedback.ACCEPTED);
        } finally {
            check(b.reservedBytes() == 0 && rival.reservedBytes() == 0 && pool.used() == 0, "workspace leak");
            rival.closeMemory();
            b.closeMemory();
        }
    }

    private static void resizedPool() {
        var pool = new PlanningMemory(200);
        var b = new PlanningBudget(0, 10, 512, () -> false, System::nanoTime).memory(pool);
        long[] reclaimed = {0};
        b.reserve(160);
        pool.limit(120);
        try (var owner = b.retained((request, level) -> {
            if (level == PlanningBudget.Pressure.CACHE) return;
            check(level == PlanningBudget.Pressure.CHECKPOINT && request == 8 && reclaimed[0] == 0, "recursive eviction");
            reclaimed[0] = b.shortage(request);
            b.release(reclaimed[0]);
        })) {
            b.reserve(8);
            check(reclaimed[0] == 48 && b.reservedBytes() == 120 && pool.used() == 120, "global excess lost");
            check(b.peakBytes() == 160, "failed debit counted as live memory");
            b.release(120);
        } finally {
            b.closeMemory();
        }
    }

    private static void nestedAndCancellation() {
        var b = new PlanningBudget(0, 10, 128, () -> false, System::nanoTime);
        var visits = new ArrayList<String>();
        b.reserve(128);
        try (var parent = b.retained((request, level) -> {
            visits.add("parent." + level);
            if (level == PlanningBudget.Pressure.CACHE) b.release(3);
        })) {
            try (var child = b.retained((request, level) -> {
                visits.add("child." + level);
                if (level == PlanningBudget.Pressure.CHECKPOINT) {
                    check(b.shortage(request) == 1, "did not recompute shortfall");
                    check(!b.tryReserve(4), "recursive trim");
                    b.release(1);
                }
            })) {
                b.reserve(4);
            }
            check(visits.equals(List.of("child.CACHE", "parent.CACHE", "child.CHECKPOINT")), "wrong tier order");
            check(b.tryReserve(2) && b.availableBytes() == 1, "outer lease not restored");
            b.cancel();
            try {
                b.reserve(2);
                throw new AssertionError("ignored cancellation");
            } catch (CancellationException expected) {
                check(visits.size() == 4 && b.availableBytes() == 1, "retired work on cancellation");
            }
        } finally { b.release(127); }
        check(b.reservedBytes() == 0 && b.searchWork() == 0, "housekeeping charged to search");
    }

    private static void sparseBoundary() {
        var stock = new HashMap<Integer, Long>();
        for (int k = 0; k <= 5000; k++) stock.put(k, 1L);
        stock.put(1, 0L);
        var b = new PlanningBudget(0, 100_000, 64L << 10, () -> false, System::nanoTime);
        try (var v = new GraphStockViewWork<>(chain(2), 2, 2, Map.copyOf(stock), Set.of(), Map.of(),
                Set.of(), false, true, CatalystPolicy.STOCK, b, System.nanoTime(), GraphStockViewWork.Variant.CANONICAL, () -> null)) {
            stock.put(0, 100L);
            while (!v.step()) {}
            check(v.result() == null, "spent a forced target or invented raw stock");
        }
        stock.put(1, 1L);
        try (var v = new GraphStockViewWork<>(chain(2), 2, 2, Map.copyOf(stock), Set.of(), Map.of(),
                Set.of(), false, true, CatalystPolicy.STOCK, b, System.nanoTime(), GraphStockViewWork.Variant.CANONICAL, () -> null)) {
            while (!v.step()) {}
            var plan = v.result();
            check(plan != null && plan.status().executable() && plan.patternTimes().size() == 2, "failed to open a scarce leaf");
            PlanVerifier.verify(plan);
        }
        check(b.reservedBytes() == 0, "sparse inventory leaked");
    }

    public static void main(String[] args) throws Exception {
        var worker = Executors.newSingleThreadExecutor();
        try {
            for (boolean global : List.of(false, true))
                for (boolean migrate : List.of(false, true)) pressure(global, migrate, worker);
            sparseBoundary();
            resizedPool();
            nestedAndCancellation();
        } finally { worker.shutdownNow(); }
    }
}
