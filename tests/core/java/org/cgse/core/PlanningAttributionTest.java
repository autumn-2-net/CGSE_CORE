// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/** An independent trace separates worker, branch and scheduler accounting. */
public final class PlanningAttributionTest {
    static PlanningBudget account() {
        var b = new PlanningBudget(0, 1_000_000, 1_000_000, 0, 64L << 20, () -> false, () -> 0L);
        b.enableMetrics();
        return b;
    }
    static long ticks(PlanningBudget b, boolean compilation) {
        return b.pipelineMetrics().costs().values().stream()
                .mapToLong(c -> compilation ? c.compilationTicks() : c.searchTicks()).sum();
    }
    static void require(boolean condition, String detail) {
        if (!condition) throw new AssertionError(detail);
    }
    static void validation(boolean migrate, boolean warm) throws Exception {
        var b = account();
        var workers = List.of(Executors.newSingleThreadExecutor(), Executors.newSingleThreadExecutor());
        var meter = new PlanningBudget.Meter();
        var origin = PlanningBudget.CandidateOrigin.INTEGER_COUNTS;
        var observation = b.observeCandidate(origin);
        try {
            for (int i = 0; i < 4; ++i) {
                int index = migrate ? (i & 1) : 0;
                boolean first = i < (migrate ? 2 : 1);
                boolean last = i == 3;
                workers.get(index).submit(() -> {
                    b.threadTicks();
                    if (first && warm) b.operation(PlanningBudget.Operation.SCAN, 0);
                    long before = b.threadTicks(), time = System.nanoTime();
                    try (var visit = meter.enter(b);
                         var trace = b.trace(PlanningCostTrace.Origin.INTEGER_COUNTS, PlanningCostTrace.Stage.VERIFY)) {
                        b.operation(PlanningBudget.Operation.SCAN, 0);
                        if (last) observation.finish(PlanningBudget.CandidateOutcome.ACCEPTED);
                    } finally {
                        observation.visit(before, time);
                    }
                }).get(5, TimeUnit.SECONDS);
            }
        } finally {
            workers.forEach(w -> w.shutdownNow());
        }
        var cost = b.pipelineMetrics().costs().get(new PlanningCostTrace.Context(
                PlanningCostTrace.Origin.INTEGER_COUNTS, PlanningCostTrace.Stage.VERIFY));
        var reported = b.candidates().origins().get(origin).validationWork();
        System.out.printf("validation migrate=%s warm=%s actualTicks=%d meter=%d reportedUnits=%d totalTicks=%d%n",
                migrate, warm, cost.searchTicks(), meter.work(), reported, ticks(b, false));
        require(cost.searchTicks() == 16 && meter.work() == 1 && reported == 1, "lost isolated ticks");
    }
    static void slice(boolean warm) throws Exception {
        var b = account();
        var w = new PlanningScheduler.Work<Boolean>() {
            int turns;
            boolean admitted;
            public boolean advance(PlanningScheduler.Slice s) {
                if (++turns == 1) {
                    if (warm) b.operation(PlanningBudget.Operation.SCAN, 0);
                    return false;
                }
                require(s.nextUncharged(), "first dispatch refused");
                b.operations(PlanningBudget.Operation.SCAN, 0, 5);
                admitted = s.nextUncharged();
                return true;
            }
            public Boolean result() { return admitted; }
        };
        try (var pool = new PlanningScheduler(1, 1, 2, 30_000_000_000L)) {
            var second = pool.submit(w, b).get(5, TimeUnit.SECONDS);
            require(!second && ticks(b, false) == (warm ? 24 : 20), "warming another slice altered its grant");
            System.out.printf("slice warm=%s secondAdmitted=%s operationTicks=20 totalTicks=%d%n",
                    warm, second, ticks(b, false));
        }
    }
    static List<GraphRecipe<String>> chain(int n) {
        var recipes = new ArrayList<GraphRecipe<String>>();
        for (int i = 0; i < n; ++i) recipes.add(new GraphRecipe<>("r" + i, "r" + i,
                List.of(new GraphRecipe.Slot<>("x" + i, 1)), Map.of("x" + (i + 1), 1L)));
        return recipes;
    }
    static void bound(boolean distinct, boolean prepared) throws Exception {
        var b = account();
        var outer = distinct ? account() : b;
        var recipes = chain(prepared ? 1 : 512);
        try (var pool = new PlanningScheduler(2, 1, 4096, 30_000_000_000L)) {
            if (prepared) {
                var w = new PreparedCatalog<>(recipes, Map.of()).build(b);
                pool.submit(w, outer).get(10, TimeUnit.SECONDS);
            } else {
                var w = new GraphCompiler<>(recipes).begin("x512", Map.of(), Set.of(), b);
                pool.submit(w, outer).get(10, TimeUnit.SECONDS);
            }
            System.out.printf("owner kind=%s distinct=%s realWork=%d outerWork=%d realPeak=%d outerPeak=%d realTraceTicks=%d%n",
                    prepared ? "prepared" : "compile", distinct, b.compilationWork(), outer.compilationWork(),
                    b.metrics().peakActiveWorkers(), outer.metrics().peakActiveWorkers(), ticks(b, true));
            require(b.compilationWork() == PlanningBudget.units(ticks(b, true)) && b.searchWork() == 0, "misattributed total");
            long peak = b.metrics().peakActiveWorkers();
            require(peak >= 1 && peak <= (prepared ? 1 : 2), "lost active owner");
            if (distinct) require(outer.nodes() == 0 && outer.metrics().peakActiveWorkers() == 0, "wrong stage account");
            if (prepared) require(b.compilationWork() == 7, "catalog dispatch charged its index twice");
            require(b.reservedBytes() == 0 && outer.reservedBytes() == 0, "leaked reservation");
        }
    }
    static void fork() throws Exception {
        var b = account();
        var meter = new PlanningBudget.Meter();
        var w = new PlanningScheduler.Work<Long>() {
            CompletableFuture<List<Integer>> children;
            public boolean advance(PlanningScheduler.Slice s) {
                try (var visit = meter.enter(b);
                     var trace = b.trace(PlanningCostTrace.Origin.INTEGER_COUNTS, PlanningCostTrace.Stage.SEARCH)) {
                    b.charge(1);
                    if (children != null) return children.isDone();
                    Supplier<Integer> scan = () -> b.operation(PlanningBudget.Operation.SCAN, 0);
                    children = s.forkStealing(PlanningBudget.Phase.SOLVE, List.of(scan, scan, scan, scan));
                    return false;
                }
            }
            public CompletableFuture<?> waitingFor() { return children; }
            public Long result() { return children.join().stream().mapToLong(Integer::longValue).sum(); }
        };
        try (var pool = new PlanningScheduler(2, 1, 2, 30_000_000_000L)) {
            var childTicks = pool.submit(w, b).get(5, TimeUnit.SECONDS);
            System.out.printf("fork parentMeter=%d childTicks=%d totalTicks=%d%n", meter.work(), childTicks, ticks(b, false));
            require(childTicks == 16 && ticks(b, false) == 48 && meter.work() == 2, "fork conservation");
        }
    }
    static void overflow(boolean compilation) {
        var b = new PlanningBudget(0, Long.MAX_VALUE, () -> false);
        b.enableMetrics();
        var m = new PlanningBudget.Meter();
        try (var visit = m.enter(b)) {
            if (compilation) b.compilationCharge(Long.MAX_VALUE);
            else b.charge(Long.MAX_VALUE);
            throw new AssertionError("expected terminal overflow");
        } catch (PlanningBudget.Exhausted expected) {
            require(ticks(b, compilation) == Long.MAX_VALUE && b.nodes() == m.work() &&
                    m.work() == PlanningBudget.units(Long.MAX_VALUE), "overflow vanished from local or global account");
            System.out.printf("overflow compilation=%s traceTicks=%d ledgerUnits=%d meterUnits=%d%n",
                    compilation, ticks(b, compilation), b.nodes(), m.work());
        }
    }
    static void combined() {
        var b = new PlanningBudget(0, Long.MAX_VALUE, Long.MAX_VALUE, 0, 64L << 20, () -> false, () -> 0L);
        b.enableMetrics();
        var m = new PlanningBudget.Meter();
        long part = Long.MAX_VALUE / PlanningBudget.WORK_SCALE;
        try (var visit = m.enter(b)) {
            b.charge(part);
            b.compilationCharge(part);
        }
        require(b.nodes() == part * 2 && m.work() == part * 2 && b.threadWork() == part * 2,
                "combined count narrowed at the signed tick boundary");
    }

    public static void main(String[] args) throws Exception {
        var tests = args.length == 0 ? List.of("validation", "slice", "bound", "fork", "overflow") : List.of(args);
        for (String test : tests) switch (test) {
            case "validation" -> { for (boolean migrate : List.of(false, true)) for (boolean warm : List.of(false, true)) validation(migrate, warm); }
            case "slice" -> { slice(false); slice(true); }
            case "bound" -> { for (boolean prepared : List.of(false, true)) for (boolean distinct : List.of(false, true)) bound(distinct, prepared); }
            case "fork" -> fork();
            case "overflow" -> { overflow(false); overflow(true); combined(); }
            default -> throw new IllegalArgumentException(test);
        }
    }
}
