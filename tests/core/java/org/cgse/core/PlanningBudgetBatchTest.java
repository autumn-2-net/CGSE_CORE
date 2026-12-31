// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.List;
import java.util.Random;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

/** Exact fractional accounting, large caller counts, and shared-request charging. */
public final class PlanningBudgetBatchTest {
    public static void main(String[] args) throws Exception {
        equivalent();
        boundaries();
        concurrent();
        for (boolean compile : List.of(false, true)) {
            simultaneous(compile, false);
            simultaneous(compile, true);
            queuedAfterLimit(compile, false);
            queuedAfterLimit(compile, true);
        }
        System.out.println("Batched budget: exact ticks, fractional handoffs, int-sized counts, cancellation and shared caps passed");
    }

    private static void equivalent() {
        var individual = budget(Long.MAX_VALUE);
        var batched = budget(Long.MAX_VALUE);
        individual.threadWork(); batched.threadWork();
        var random = new Random(833729);
        long ticks = 0;
        for (int trial = 0; trial < 2048; trial++) {
            var operation = PlanningBudget.Operation.values()[random.nextInt(3)];
            int bits = random.nextInt(8192) - 64, count = random.nextInt(65);
            long expected = 0;
            for (int i = 0; i < count; i++) expected += individual.operation(operation, bits);
            check(batched.operations(operation, bits, count) == expected, "Different operation weight");
            ticks += expected;
            check(individual.nodes() == PlanningBudget.units(ticks) && batched.nodes() == individual.nodes(), "Different request charge");
            check(batched.threadWork() == individual.threadWork(), "Lost fractional worker charge");
            check(batched.remainingWork() == individual.remainingWork(), "Different remaining allowance");
        }
    }

    private static void boundaries() {
        for (var operation : PlanningBudget.Operation.values()) {
            var budget = budget(Long.MAX_VALUE);
            budget.threadWork();
            long expected = (long) Integer.MAX_VALUE * operation.ticks *
                    (operation == PlanningBudget.Operation.SCAN ? 1 : 32);
            check(budget.operations(operation, Integer.MAX_VALUE, Integer.MAX_VALUE) == expected, "Int count overflow");
            check(budget.nodes() == PlanningBudget.units(expected) && budget.threadWork() == budget.nodes(), "Large count accounting");
            long before = budget.nodes();
            try { budget.operations(operation, 64, -1); throw new AssertionError("Negative count accepted"); }
            catch (IllegalArgumentException expectedFailure) {}
            check(budget.nodes() == before, "Invalid count charged");
        }
        var budget = budget(1);
        budget.operations(PlanningBudget.Operation.SCAN, 0, 4);
        check(budget.remainingWork() == 0, "Fractional cap not consumed");
        try { budget.operations(PlanningBudget.Operation.SCAN, 0, 1); throw new AssertionError("Cap bypassed"); }
        catch (PlanningBudget.Exhausted expected) { check(expected.limit() == PlanningBudget.Limit.SEARCH_LIMIT, "Wrong cap"); }

        var overflow = budget(Long.MAX_VALUE);
        overflow.charge(Long.MAX_VALUE / PlanningBudget.WORK_SCALE);
        for (int i = 0; i < 2; i++) {
            try { overflow.operations(PlanningBudget.Operation.INTEGER, 64, Integer.MAX_VALUE); throw new AssertionError("Saturation reopened"); }
            catch (PlanningBudget.Exhausted expected) {}
            check(overflow.nodes() == PlanningBudget.units(Long.MAX_VALUE) && overflow.remainingWork() == 0, "Not sticky");
        }
        var stop = new AtomicBoolean();
        var cancelled = new PlanningBudget(0, 100, 1L << 20, stop::get, System::nanoTime);
        stop.set(true);
        try { cancelled.operations(PlanningBudget.Operation.SCAN, 0, 0); throw new AssertionError("Empty batch ignored cancellation"); }
        catch (CancellationException expected) {}
        check(cancelled.nodes() == 0, "Cancelled batch charged");
    }

    private static void concurrent() throws Exception {
        var executor = Executors.newFixedThreadPool(4);
        try {
            var budget = budget(10_000_000);
            var jobs = new java.util.ArrayList<Future<Long>>();
            for (int t = 0; t < 4; t++) jobs.add(executor.submit(() -> {
                long before = budget.threadWork();
                for (int i = 0; i < 1000; i++) budget.operations(PlanningBudget.Operation.SCAN, 0, 7);
                return budget.threadWork() - before;
            }));
            long total = 0;
            for (var job : jobs) { long work = job.get(); check(work == 1750, "Foreign worker charge"); total += work; }
            check(budget.nodes() == total, "Shared batch charge lost");
        } finally { executor.shutdownNow(); }
    }

    /** A refused block advances diagnostics but never grants part of a
     * mutation. The sum of whole admitted operations has one exact boundary. */
    private static void simultaneous(boolean compile, boolean detailed) throws Exception {
        var executor = Executors.newFixedThreadPool(4);
        try {
            var b = budget(257);
            b.enableMetrics();
            if (detailed) b.enableAlgorithmMetrics();
            if (compile) b.compilationScan(); else b.operation(PlanningBudget.Operation.SCAN, 1);
            var start = new CountDownLatch(1);
            var jobs = new java.util.ArrayList<Future<Long>>();
            var failures = new ConcurrentLinkedQueue<String>();
            for (long block : new long[]{2, 3, 5, 7}) jobs.add(executor.submit(() -> {
                start.await();
                long admitted = 0;
                while (true) {
                    try (var outer = b.algorithm("coordinator"); var child = b.algorithm("block-" + block)) {
                        if (compile) b.compilationCharge(block); else b.charge(block);
                        admitted += block;
                    } catch (PlanningBudget.Exhausted stop) {
                        check(stop.limit() == PlanningBudget.Limit.SEARCH_LIMIT, "Wrong rejected partition");
                        failures.add(stop.getMessage());
                        return admitted;
                    }
                }
            }));
            start.countDown();
            long accepted = 0;
            for (var job : jobs) accepted += job.get(5, TimeUnit.SECONDS);
            long ticks = accepted * PlanningBudget.WORK_SCALE + PlanningBudget.Operation.SCAN.ticks;
            check(accepted <= 256 && accepted >= 250, "Granted a partial or over-cap block");
            check(failures.size() == 4 && b.workRejected(), "Reopened a rejected account");
            check(b.admittedTicks(compile) == ticks, "Rejected work reported as admitted");
            check(b.nodes() == accepted + 1 + 2 + 3 + 5 + 7, "Rejected blocks disappeared from diagnostics");
            var report = b.algorithmMetrics();
            long refused = 17L * PlanningBudget.WORK_SCALE;
            check((compile ? report.admittedCompilationTicks() : report.admittedSearchTicks()) == ticks &&
                    (compile ? report.refusedCompilationTicks() : report.refusedSearchTicks()) == refused,
                    "Reported utilization includes a refused primitive");
            if (detailed) {
                long paid = 0;
                for (long block : new long[]{2, 3, 5, 7}) {
                    var service = report.algorithms().get("block-" + block);
                    check((compile ? service.refusedCompilationTicks() : service.refusedSearchTicks()) ==
                            block * PlanningBudget.WORK_SCALE, "Misattributed rejected worker debit");
                    paid += compile ? service.admittedCompilationTicks() : service.admittedSearchTicks();
                }
                var parent = report.algorithms().get("coordinator");
                check(paid == accepted * PlanningBudget.WORK_SCALE && parent.searchTicks() == 0 &&
                        parent.compilationTicks() == 0 && parent.refusedSearchTicks() == 0 &&
                        parent.refusedCompilationTicks() == 0, "Rejected debit crossed scopes");
            }
            for (String detail : failures)
                check(detail.contains("admitted_ticks=" + ticks + ";"), "Workers saw different committed prefixes: " + detail);
            if (compile) b.check(); else b.compilationCheck();
            check((compile ? b.searchWork() : b.compilationWork()) == 1, "A domain stop leaked onto another ledger");
            PlanningCostTraceTest.conserved(b);
        } finally { executor.shutdownNow(); }
    }

    /** A single worker fixes the interleaving. In the ordinary fork its
     * coordinator crosses the cap first. In a stealing wave task 1 does. */
    private static void queuedAfterLimit(boolean compile, boolean steal) throws Exception {
        var b = budget(8);
        var entered = new AtomicInteger();
        var phase = compile ? PlanningBudget.Phase.BUILD : PlanningBudget.Phase.SOLVE;
        Supplier<Integer> cross = () -> {
            if (compile) b.compilationCharge(9); else b.charge(9);
            throw new AssertionError("Reserved a rejected block");
        };
        Supplier<Integer> stale = entered::incrementAndGet;
        var owner = new PlanningScheduler.Work<Integer>() {
            CompletableFuture<?> wave;
            public boolean advance(PlanningScheduler.Slice slice) {
                if (wave != null) {
                    wave.join();
                    throw new AssertionError("A refused wave completed");
                }
                if (steal) wave = slice.forkStealing(phase, List.of(cross, stale));
                else {
                    wave = slice.fork(phase, List.of(stale));
                    try { cross.get(); } catch (PlanningBudget.Exhausted expected) {
                        check(expected.limit() == PlanningBudget.Limit.SEARCH_LIMIT, "Unexpected pre-wave stop");
                    }
                }
                return false;
            }
            public CompletableFuture<?> waitingFor() { return wave; }
            public Integer result() { throw new AssertionError("No fresh result"); }
            public Integer limited(PlanningBudget.Exhausted stop) {
                check(stop.limit() == PlanningBudget.Limit.SEARCH_LIMIT, "Unexpected wave stop");
                return entered.get();
            }
        };
        try (var scheduler = new PlanningScheduler(1, 1, 128, TimeUnit.SECONDS.toNanos(1))) {
            int starts = scheduler.submit(owner, b).get(5, TimeUnit.SECONDS);
            check(starts == 0 && b.nodes() == 9 && b.reservedBytes() == 0, "Dispatched stale request work");
        }
    }

    private static PlanningBudget budget(long work) {
        return new PlanningBudget(0, work, 1L << 20, () -> false, System::nanoTime);
    }
    private static void check(boolean value, String message) { if (!value) throw new AssertionError(message); }
}
