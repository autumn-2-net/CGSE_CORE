// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/** Optional port compilation is independent; evaluating current demand still costs search work. */
public final class DemandCacheBudgetTest {
    public static void main(String[] args) throws Exception {
        accounts();
        declinedBeforeStart();
        check(headerBytes(1) == headerBytes(4096), "Unpaid ports inflated cache residency");
        wrappedStops();
        shortOrders();
        boundaries();
        limits();
        concurrency();
        service();
        System.out.println("Demand cache: independent accounts, quota/refusal/retry, topology identity, current inventory and concurrent preparation passed");
    }

    private static GraphCompiler.CacheEntry resident(GraphCompiler<?> compiler) {
        return compiler.cacheMetrics().caches().get("demand_program");
    }

    private static void declinedBeforeStart() {
        var compiler = compiler();
        var graph = compiler.compile("k64", Map.of(), Set.of(), budget());
        var cancelled = new PlanningBudget(0, 1, () -> true);
        try { compiler.demandProgram(graph, cancelled); throw new AssertionError("Cold cancellation"); }
        catch (CancellationException expected) {}
        check(resident(compiler).entries() == 0, "Cancelled lookup warmed a new topology");
        var zero = new PlanningBudget(0, 1, 1, 0, 1, () -> false, System::nanoTime);
        check(compiler.demandProgram(graph, zero) == null, "Premature program");
        check(compiler.demandProgram(graph, zero) == null, "Zero allowance published a program");
        check(resident(compiler).entries() == 0, "Read-only misses evicted or retained a topology");
        check(compiler.demandProgram(graph, budget()) == null, "First paid observation built a program");
        var before = resident(compiler);
        for (int cut = 1; cut <= 2; cut++) {
            var polls = new AtomicInteger();
            int stop = cut;
            var b = new PlanningBudget(0, 1, () -> polls.incrementAndGet() >= stop);
            try { compiler.demandProgram(graph, b); throw new AssertionError("Preparation cancellation"); }
            catch (CancellationException expected) {}
            check(b.cachePreparationWork() == 0, "Cancelled before first payment");
        }
        var spent = budget();
        try (var visit = new WorkerVisit(1, Long.MAX_VALUE).begin(spent)) {
            spent.charge(1);
            check(compiler.demandProgram(graph, spent) == null, "Started on a spent visit");
        }
        var after = resident(compiler);
        check(zero.cacheAccessWork() > 0 && zero.cachePreparationWork() == 0 && spent.cachePreparationWork() == 0 &&
                after.estimatedBytes() == before.estimatedBytes() && after.weight() == before.weight(),
                "Declined preparation retained unpaid storage");
        check(compiler.demandProgram(graph, budget()) != null, "Decline poisoned a later request");
    }

    /** Pay just the region header, then let a later order read the actual ports. */
    private static long headerBytes(int width) {
        var inputs = new ArrayList<GraphRecipe.Slot<Integer>>();
        for (int i = 1; i <= width; i++) inputs.add(new GraphRecipe.Slot<>(i, 1));
        var row = new GraphRecipe<>("r", "r", inputs, Map.of(0, 1L));
        var compiler = new GraphCompiler<>(List.of(row));
        var graph = new GraphCompiler.Compiled<>(Map.of("r", row), Map.of(0, row),
                List.of(new GraphCompiler.Region<>(List.of(row), false)));
        var b = new PlanningBudget(0, 1, 1, 1, 1, () -> false, System::nanoTime);
        compiler.demandProgram(graph, b);
        var before = resident(compiler);
        check(b.tryCacheScan(3) && compiler.demandProgram(graph, b) == null && b.remainingCachePreparationTicks() == 0,
                "First order should afford only the region header");
        var after = resident(compiler);
        check(after.weight() == before.weight() + 1, "Unpaid ports increased eviction weight");
        var next = budget();
        long room = next.remainingCachePreparationTicks();
        var ready = compiler.demandProgram(graph, next);
        check(ready != null && ready.region(0).inputs() == width &&
                room - next.remainingCachePreparationTicks() == 2L * (width + 1) * PlanningBudget.Operation.SCAN.ticks,
                "A later order should pay for only the remaining ports");
        return after.estimatedBytes() - before.estimatedBytes();
    }

    private static void wrappedStops() {
        for (var stop : List.of(new CancellationException(), new PlanningBudget.Exhausted(PlanningStatus.Stop.TIMEOUT))) {
            var compiler = compiler();
            var graph = compiler.compile("k64", Map.of(), Set.of(), budget());
            var first = new PlanningBudget(0, 1, 1, 40, 1, () -> false, System::nanoTime);
            compiler.demandProgram(graph, first);
            check(compiler.demandProgram(graph, first) == null, "Unexpected full program");
            var polls = new AtomicInteger();
            var cut = new PlanningBudget(0, 1, 1, 40, 1, () -> {
                if (polls.incrementAndGet() == 5) throw new CompletionException(new IllegalStateException(stop));
                return false;
            }, System::nanoTime);
            try { compiler.demandProgram(graph, cut); throw new AssertionError("Lost wrapped stop"); }
            catch (RuntimeException failure) {
                check(PlanRetention.cause(failure) == stop || PlanRetention.exhaustion(failure) == stop,
                        "Changed stop identity");
            }
            var next = new PlanningBudget(0, 1, 1, 41, 1, () -> false, System::nanoTime);
            check(compiler.demandProgram(graph, next) != null, "Wrapped stop discarded another order's work");
            long left = first.remainingCachePreparationTicks() + cut.remainingCachePreparationTicks() +
                    next.remainingCachePreparationTicks();
            check((40 + 40 + 41) * PlanningBudget.WORK_SCALE - left == 320 * PlanningBudget.Operation.SCAN.ticks,
                    "Rebuilt a previously paid region or port");
        }
    }

    private static void shortOrders() throws Exception {
        int n = 4;
        var rows = new ArrayList<GraphRecipe<Integer>>();
        for (int i = 1; i <= n; i++) rows.add(new GraphRecipe<>("r" + i, "r" + i,
                List.of(new GraphRecipe.Slot<>(i - 1, 1)), Map.of(i, 1L)));
        var compiler = new GraphCompiler<>(rows);
        var graph = compiler.compile(n, Map.of(), Set.of(), budget());
        var reader = new PlanningBudget(0, 1, 1, 0, 1, () -> false, System::nanoTime);
        check(compiler.demandProgram(graph, reader) == null && resident(compiler).entries() == 0, "Read-only probe");
        check(compiler.demandProgram(graph, budget()) == null, "First observation");
        long ticks = 0;
        GraphDemandProgram<Integer> ready = null;
        try (var scheduler = new PlanningScheduler(1, 1, 1, Long.MAX_VALUE)) {
            // One paid region and two paid ports per recipe, across separate orders.
            for (int i = 0; i < 3 * n && ready == null; i++) {
                var b = budget();
                long available = b.remainingCachePreparationTicks();
                var order = new GraphPlanningWork<>(compiler, n, 1, Map.of(0, 1L), false, true, b);
                var plan = scheduler.submit(order, b).get(5, TimeUnit.SECONDS);
                check(plan.status().executable() && b.reservedBytes() == 0, "Short visit lost current order");
                PlanVerifier.verifyRuntimeInventory(plan);
                ticks += available - b.remainingCachePreparationTicks();
                ready = compiler.demandProgram(graph, reader);
            }
        }
        check(ready != null && ticks == 5L * n * PlanningBudget.Operation.SCAN.ticks &&
                reader.cachePreparationWork() == 0 && compiler.demandProgram(graph, reader) == ready,
                "One-step orders lost their cursor or charged a port twice, ticks=" + ticks);
    }

    private static void accounts() {
        var compiler = compiler(); var graph = compiler.compile("k64", Map.of(), Set.of(), budget());
        var b = budget(); b.threadWork(); b.threadSearchWork();
        check(compiler.demandProgram(graph, b) == null, "First observation prepared an unused program");
        var p = compiler.demandProgram(graph, b);
        System.out.println("demand preparation: search=" + b.searchWork() + "; compile=" + b.compilationWork() +
                "; cache=" + b.cachePreparationWork() + "; request_peak=" + b.peakBytes());
        check(p != null && b.nodes() == 0 && b.threadWork() == 0 && b.threadSearchWork() == 0 && b.peakBytes() == 0,
                "Demand cache preparation consumed solver accounts");
        check(b.cachePreparationWork() > 0, "Port preparation went uncharged");
        var equivalent = new GraphCompiler.Compiled<>(graph.recipes(), Map.copyOf(graph.selected()), graph.regions());
        check(compiler.demandProgram(equivalent, budget()) == p, "Topology reuse cloned a request-specific wrapper");
        for (long quantity : new long[]{1, 17, 1_000_000, Long.MAX_VALUE / 4}) for (long stock : new long[]{0, quantity}) {
            var inventory = stock == 0 ? Map.<String, Long>of() : Map.of("k0", stock);
            var direct = solve(graph, null, quantity, inventory); var cached = solve(equivalent, p, quantity, inventory);
            check(direct.status().equals(cached.status()) && direct.missingExact().equals(cached.missingExact()) &&
                    direct.steps().equals(cached.steps()), "Cached ports changed current stock/quantity semantics");
            if (cached.status().executable()) { PlanVerifier.verify(cached); PlanVerifier.verifyRuntimeInventory(cached); }
        }
        var foreign = compiler().compile("k64", Map.of(), Set.of(), budget());
        try { solve(foreign, p, 1, Map.of("k0", 1L)); throw new AssertionError("Foreign topology accepted"); }
        catch (IllegalArgumentException expected) {}
    }

    private static void boundaries() {
        for (boolean cacheFull : new boolean[]{false, true}) {
            var compiler = compiler(); var graph = compiler.compile("k64", Map.of(), Set.of(), budget());
            var b = new PlanningBudget(0, 1, 1, () -> false, System::nanoTime); b.charge(1); b.reserve(1);
            compiler.demandProgram(graph, b);
            if (cacheFull) check(b.tryCacheScan((int) PlanningBudget.CACHE_PREPARATION_WORK * 4), "Cannot consume cache quota");
            check((compiler.demandProgram(graph, b) != null) != cacheFull, "Wrong independent quota admission");
            check(b.nodes() == 1 && b.peakBytes() == 1 && b.reservedBytes() == 1 && b.failureDetail().isEmpty(), "Optional refusal changed solver state");
            b.release(1);
            check(compiler.demandProgram(graph, budget()) != null, "Refusal was cached as permanent failure");
        }
        for (int cut = 1; cut <= 260; cut++) {
            var compiler = compiler(); var graph = compiler.compile("k64", Map.of(), Set.of(), budget());
            compiler.demandProgram(graph, budget()); var checks = new AtomicInteger(); int limit = cut;
            var b = new PlanningBudget(0, 1, 1, () -> checks.incrementAndGet() >= limit, System::nanoTime);
            try { compiler.demandProgram(graph, b); } catch (CancellationException ignored) {}
            check(b.nodes() == 0 && b.peakBytes() == 0, "Cancelled preparation used request accounts");
            check(compiler.cacheMetrics().caches().get("demand_preparation").estimatedBytes() == 0, "Cancelled preparation leaked");
            check(compiler.demandProgram(graph, budget()) != null, "Cancelled preparation poisoned retry");
        }
    }

    private static void limits() {
        for (int scans = 0; scans <= 320; scans++) {
            var compiler = compiler(); var graph = compiler.compile("k64", Map.of(), Set.of(), budget());
            var b = budget(); compiler.demandProgram(graph, b);
            check(b.tryCacheScan((int) PlanningBudget.CACHE_PREPARATION_WORK * 4 - scans), "Cannot set partial quota");
            check((compiler.demandProgram(graph, b) != null) == (scans == 320), "Partial program was published: " + scans);
            check(b.nodes() == 0 && b.peakBytes() == 0 && b.failureDetail().isEmpty(), "Partial quota consumed solver allowance");
            check(compiler.cacheMetrics().caches().get("demand_preparation").estimatedBytes() == 0, "Partial preparation leaked");
            check(compiler.demandProgram(graph, budget()) != null, "Partial program poisoned later requests");
        }
        var compiler = compiler(); var graph = compiler.compile("k64", Map.of(), Set.of(), budget());
        for (int i = 0; i < 12; i++) {
            var view = new GraphCompiler.Compiled<>(graph.recipes(), graph.selected(), List.copyOf(new ArrayList<>(graph.regions())));
            compiler.demandProgram(view, budget()); check(compiler.demandProgram(view, budget()) != null, "No bounded program");
        }
        var resident = compiler.cacheMetrics().caches().get("demand_program");
        check(resident.entries() == 8 && resident.evictions() == 4 && resident.estimatedBytes() <= 8L << 20, "Unbounded port residency");

        var slots = new ArrayList<GraphRecipe.Slot<String>>();
        for (int i = 0; i < 23_000; i++) slots.add(new GraphRecipe.Slot<>("in" + i, 1));
        var wide = new GraphRecipe<>("wide", "wide", slots, Map.of("out", 1L));
        var wideCompiler = new GraphCompiler<>(List.of(wide));
        var wideGraph = new GraphCompiler.Compiled<>(Map.of("wide", wide), Map.of("out", wide), List.of(new GraphCompiler.Region<>(List.of(wide), false)));
        wideCompiler.demandProgram(wideGraph, budget());
        var b = budget(); check(wideCompiler.demandProgram(wideGraph, b) == null, "Partial wide program was returned");
        check(b.nodes() == 0 && b.peakBytes() == 0 && wideCompiler.cacheMetrics().caches().get("demand_preparation").estimatedBytes() == 0,
                "Wide optional program used request workspace");
        var clock = new AtomicLong(); var timed = new PlanningBudget(1, 1, 1, () -> false, clock::get); timed.start();
        check(wideCompiler.demandProgram(wideGraph, budget()) != null, "Wide unit ports did not resume");
        clock.set(1_000_000);
        try { wideCompiler.demandProgram(wideGraph, timed); throw new AssertionError("Timeout ignored"); }
        catch (PlanningBudget.Exhausted expected) { check(expected.limit() == PlanningStatus.Stop.TIMEOUT, "Wrong timeout"); }
        check(wideCompiler.cacheMetrics().caches().get("demand_preparation").estimatedBytes() == 0, "Timed preparation leaked");
    }

    private static void service() {
        var inputs = new ArrayList<GraphRecipe.Slot<Integer>>();
        var stock = new LinkedHashMap<Integer, Long>();
        for (int i = 0; i < 1024; i++) {
            inputs.add(new GraphRecipe.Slot<>(i, 1));
            stock.put(i, 1L);
        }
        int target = inputs.size();
        var compiler = new GraphCompiler<>(List.of(new GraphRecipe<>("wide", "wide", inputs, Map.of(target, 1L))));
        var graph = compiler.compile(target, Map.of(), Set.of(), budget());
        compiler.demandProgram(graph, budget());
        var cached = compiler.demandProgram(graph, budget());
        check(cached != null, "No program for paid-visit comparison");
        long cold = 0;
        for (boolean warm : List.of(false, true)) {
            var b = warm ? new PlanningBudget(0, cold, 1, 0, 128L << 20, () -> false, System::nanoTime) : budget();
            var program = warm ? compiler.demandProgram(graph, b) : null;
            check(!warm || program == cached && b.nodes() == 0 && b.cacheAccessWork() > 0, "Charged a direct hit");
            try (var solve = new GraphSolve<>(graph, target, 1, stock, Set.of(), Map.of(), false, true,
                    b, System.nanoTime(), CatalystPolicy.MINIMAL, stock).program(program)) {
                boolean done;
                do {
                    long before = b.serviceTicks();
                    done = CountFrontierChecks.visit(b, 1, solve::step);
                    check(b.serviceTicks() - before <= PlanningBudget.WORK_SCALE, "Overran the service grant");
                } while (!done);
                check(solve.result().status().executable(), "Lost a paid plan");
                PlanVerifier.verify(solve.result());
                PlanVerifier.verifyRuntimeInventory(solve.result());
            }
            check(b.reservedBytes() == 0 && b.searchWork() >= inputs.size(), "Skipped live demand");
            if (!warm) cold = b.searchWork();
            else check(b.searchWork() == cold, "Inconsistent propagation work");
        }
    }

    private static void concurrency() throws Exception {
        var compiler = compiler(); var graph = compiler.compile("k64", Map.of(), Set.of(), budget());
        compiler.demandProgram(graph, budget()); var entered = new CountDownLatch(1); var release = new CountDownLatch(1);
        var b = new PlanningBudget(0, 1, 1, () -> {
            entered.countDown();
            try { if (!release.await(10, TimeUnit.SECONDS)) throw new AssertionError("Preparation gate timed out"); }
            catch (InterruptedException e) { throw new AssertionError(e); }
            return false;
        }, System::nanoTime);
        var pool = Executors.newFixedThreadPool(2);
        try {
            var first = pool.submit(() -> compiler.demandProgram(graph, b));
            check(entered.await(5, TimeUnit.SECONDS), "Preparation never began");
            var second = pool.submit(() -> {
                long active = compiler.cacheMetrics().caches().get("demand_preparation").estimatedBytes();
                check(active > 0 && active < GraphDemandProgram.MAX_BYTES, "Wrong preparation footprint " + active);
                var other = budget(); check(compiler.demandProgram(graph, other) == null && other.cachePreparationWork() == 0,
                        "Concurrent preparation repeated the same topology");
                for (int i = 0; i < 20; i++) {
                    var view = new GraphCompiler.Compiled<>(graph.recipes(), graph.selected(),
                            List.copyOf(new ArrayList<>(graph.regions())));
                    check(compiler.demandProgram(view, other) == null, "Consumed a foreign program");
                }
            });
            second.get(5, TimeUnit.SECONDS); release.countDown(); var program = first.get(5, TimeUnit.SECONDS);
            check(program != null && compiler.demandProgram(graph, budget()) == program, "Complete publication was lost");
            check(compiler.cacheMetrics().caches().get("demand_preparation").estimatedBytes() == 0, "Completed preparation leaked");
        } finally { release.countDown(); pool.shutdownNow(); }
    }

    private static GraphPlan<String> solve(GraphCompiler.Compiled<String> graph, GraphDemandProgram<String> program,
                                           long amount, Map<String, Long> stock) {
        var b = budget();
        try (var solve = new GraphSolve<>(graph, "k64", amount, stock, Set.of(), Map.of(), false, true,
                b, System.nanoTime(), CatalystPolicy.MINIMAL, stock).program(program)) {
            while (!solve.step()) {}
            check(b.searchWork() > 0 && b.cachePreparationWork() == 0, "Current demand became uncharged preparation");
            return solve.result();
        } finally { check(b.reservedBytes() == 0, "Demand solver leaked"); }
    }
    private static GraphCompiler<String> compiler() {
        var recipes = new ArrayList<GraphRecipe<String>>();
        for (int i = 0; i < 64; i++) recipes.add(new GraphRecipe<>("r" + i, "r" + i,
                List.of(new GraphRecipe.Slot<>("k" + i, 1)), Map.of("k" + (i + 1), 1L)));
        return new GraphCompiler<>(recipes);
    }
    private static PlanningBudget budget() { return new PlanningBudget(0, 4_000_000, 128L << 20, () -> false, System::nanoTime); }
    private static void check(boolean ok, String message) { if (!ok) throw new AssertionError(message); }
}
