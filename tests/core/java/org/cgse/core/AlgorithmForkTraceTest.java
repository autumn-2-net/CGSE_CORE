// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/** The active producer may differ from the ticket receiving the virtual service. */
public final class AlgorithmForkTraceTest {
    public static void main(String[] args) throws Exception {
        for (String mode : args.length == 0 ? new String[]{"same", "direct", "nested", "ticket", "edges",
                "parked", "detached", "release", "transfer", "wide"} : args)
            switch (mode) {
                case "same" -> same();
                case "edges" -> edges();
                case "parked", "detached" -> waits(mode.equals("parked"));
                case "release", "transfer", "wide" -> reclaimed(mode);
                case "direct", "nested", "ticket" -> {
                    fork(mode, false);
                    fork(mode, true);
                }
                default -> throw new IllegalArgumentException(mode);
            }
    }

    private static void await(CountDownLatch gate) {
        try {
            if (!gate.await(5, TimeUnit.SECONDS)) throw new AssertionError("Missed buffer handoff");
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw new AssertionError(failure);
        }
    }

    private static void reclaimed(String mode) throws Exception {
        long limit = mode.equals("wide") ? Long.MAX_VALUE : 100;
        long first = mode.equals("wide") ? limit - 1 : limit;
        var pool = new PlanningMemory(limit);
        var b = new PlanningBudget(0, 16, limit, () -> false, System::nanoTime).memory(pool);
        b.enableAlgorithmMetrics();
        var work = new PlanningScheduler.Work<Boolean>() {
            @Override public boolean advance(PlanningScheduler.Slice slice) {
                try (var owner = b.algorithm("reuse")) {
                    b.reserve(first);
                    if (mode.equals("transfer")) {
                        // The other worker must execute the disposal while this
                        // coordinator still holds its original visit.
                        var start = new CountDownLatch(1);
                        var released = new CountDownLatch(1);
                        var wave = slice.fork(List.of(() -> { await(start); return true; }));
                        slice.releaseAfter(wave, () -> { b.release(first); released.countDown(); });
                        start.countDown();
                        await(released);
                    } else {
                        try (var child = b.algorithm("dispose")) { b.release(first); }
                    }
                    b.reserve(limit);
                    b.release(limit);
                }
                return true;
            }
            @Override public Boolean result() { return true; }
        };
        try (var scheduler = new PlanningScheduler(2, 1, 16, Long.MAX_VALUE)) {
            scheduler.submit(work, b).get(10, TimeUnit.SECONDS);
        }
        var owner = b.algorithmMetrics().algorithms().get("reuse");
        if (owner.peakVisitBytes() != limit || owner.peakRequestBytes() != limit ||
                b.peakBytes() != limit || b.reservedBytes() != 0 || pool.used() != 0)
            throw new AssertionError("Reused allocation counted as live " + owner);
    }

    private static void pending(PlanningBudget b, String name, boolean waiting) {
        var before = b.algorithmMetrics().algorithms().get(name);
        var after = b.algorithmMetrics().algorithms().get(name);
        long ready = after.queuedNanos() - before.queuedNanos();
        long blocked = after.waitingNanos() - before.waitingNanos();
        if (waiting ? ready != 0 || blocked <= 0 : ready <= 0 || blocked != 0)
            throw new AssertionError(name + " waiting=" + waiting + " queued=" + ready + " blocked=" + blocked);
    }

    private static void waits(boolean park) throws Exception {
        var b = new PlanningBudget(0, 16, () -> false);
        b.enableAlgorithmMetrics();
        var parent = new AnytimeQueue(b);
        var child = new AnytimeQueue(b);
        parent.add(1, "group");
        child.add(2, "nested");
        var job = new PlanningScheduler.Work<Boolean>() {
            CompletableFuture<Void> drain;
            @Override public boolean advance(PlanningScheduler.Slice slice) {
                if (drain != null) {
                    drain.join();
                    pending(b, "group", false);
                    pending(b, "nested", false);
                    return true;
                }
                try (var outer = parent.select().begin()) {
                    CompletableFuture<?> first;
                    try (var inner = child.select().begin()) {
                        first = slice.fork(List.of(() -> {
                            pending(b, "group", park);
                            pending(b, "nested", park);
                            b.charge(1);
                            return true;
                        }));
                    }
                    var second = slice.fork(List.of(() -> {
                        // Only the enclosing ticket still awaits a supplier.
                        pending(b, "group", park);
                        pending(b, "nested", false);
                        b.charge(1);
                        return true;
                    }));
                    drain = CompletableFuture.allOf(first, second);
                }
                pending(b, "group", false);
                pending(b, "nested", false);
                return false;
            }
            @Override public CompletableFuture<?> waitingFor() { return park ? drain : null; }
            @Override public Boolean result() { return true; }
            @Override public void close() { child.finish(); parent.finish(); }
        };
        // FIFO order places both suppliers after the coordinator exits,
        // before its next visit. Neither supplier waits on its own pool.
        try (var scheduler = new PlanningScheduler(1, 2, 16, Long.MAX_VALUE)) {
            scheduler.submit(job, b).get(5, TimeUnit.SECONDS);
        }
        if (b.searchWork() != 2 || !b.algorithmMetrics().equals(b.algorithmMetrics()))
            throw new AssertionError("Unstable donated service");
    }

    private static void same() {
        var b = new PlanningBudget(0, 16, () -> false);
        b.enableAlgorithmMetrics();
        var group = new AnytimeQueue(b);
        var child = new AnytimeQueue(b);
        group.add(1, "same");
        child.add(2, "same");
        try (var outer = group.select().begin()) {
            b.reserve(100);
            try (var mark = b.algorithm("same")) {
                b.reserve(40);
                b.charge(1);
                try (var other = child.select().begin()) {
                    b.reserve(20);
                    b.algorithmEvent(AlgorithmEvent.CONFLICT);
                    b.release(20);
                }
                b.release(40);
            }
            b.release(100);
        }
        group.finish();
        child.finish();
        var rows = b.algorithmMetrics().instances();
        var first = rows.get(0).usage();
        var second = rows.get(1).usage();
        if (rows.size() != 2 || rows.get(0).id() == rows.get(1).id() ||
                first.dispatches() != 1 || first.peakVisitBytes() != 140 || !first.events().isEmpty() ||
                second.dispatches() != 1 || second.peakVisitBytes() != 20 ||
                !second.events().equals(Map.of(AlgorithmEvent.CONFLICT, 1L)) || b.reservedBytes() != 0)
            throw new AssertionError("Nested labels split a visit or merged independent tickets " + rows);
    }

    private static void fork(String mode, boolean steal) throws Exception {
        var b = new PlanningBudget(0, 16, () -> false);
        b.enableAlgorithmMetrics();
        var parent = new AnytimeQueue(b);
        boolean ticket = !mode.equals("direct");
        boolean leaf = !mode.equals("ticket");
        if (ticket) parent.add(1, "parent");
        String expected = leaf ? "leaf" : "parent";
        Supplier<Object> supplier = () -> {
            b.charge(1);
            b.compilationScan();
            b.algorithmEvent(AlgorithmEvent.CANDIDATE);
            var value = new Object();
            b.attribute(value);
            return value;
        };
        var order = new PlanningScheduler.Work<List<Object>>() {
            CompletableFuture<List<Object>> wave;
            @Override public boolean advance(PlanningScheduler.Slice slice) {
                if (wave != null) return true;
                try (var outer = ticket ? parent.select().begin() : null;
                     var source = leaf ? b.algorithm("leaf") : null) {
                    wave = steal ? slice.forkStealing(PlanningBudget.Phase.SOLVE, List.of(supplier, supplier))
                            : slice.fork(PlanningBudget.Phase.SOLVE, List.of(supplier));
                }
                // A single worker guarantees the origin has exited before the suppliers start.
                parent.finish();
                return false;
            }
            @Override public CompletableFuture<?> waitingFor() { return wave; }
            @Override public List<Object> result() { return wave.join(); }
        };
        List<Object> values;
        try (var scheduler = new PlanningScheduler(1, 1, 16, Long.MAX_VALUE)) {
            values = scheduler.submit(order, b).get(5, TimeUnit.SECONDS);
        }
        long count = steal ? 2 : 1;
        var report = b.algorithmMetrics();
        var owner = report.algorithms().get(expected);
        if (values.size() != count || values.stream().anyMatch(value -> !expected.equals(b.sourceOf(value))) ||
                owner.dispatches() != 2 || owner.searchTicks() != count * PlanningBudget.WORK_SCALE ||
                owner.compilationTicks() != count * 4 || !owner.events().equals(Map.of(AlgorithmEvent.CANDIDATE, count)) ||
                report.unassignedSearchTicks() != 0 || report.unassignedCompilationTicks() != 0 ||
                report.algorithms().values().stream().filter(u -> !u.events().isEmpty()).count() != 1 ||
                ticket && report.algorithms().get("parent").serviceTicks() != owner.searchTicks() + owner.compilationTicks())
            throw new AssertionError("Lost producer on " + mode + " steal=" + steal + " " + report);
    }

    private static void edges() throws Exception {
        int size = 512;
        var recipes = new ArrayList<GraphRecipe<Integer>>();
        for (int i = 0; i < size; i++)
            recipes.add(new GraphRecipe<>("r" + i, "r" + i, List.of(new GraphRecipe.Slot<>(i, 1)),
                    Map.of((i + 1) % size, 1L)));
        var b = new PlanningBudget(0, 100_000, () -> false);
        b.enableAlgorithmMetrics();
        var graph = new GraphCompiler<>(recipes).begin(0, Map.of(), Set.of(), b);
        var order = new PlanningScheduler.Cursor<Integer>() {
            boolean parallel;
            @Override public TaskTransition resume(PlanningScheduler.Slice slice) {
                try (var stage = b.algorithm("graph.compile")) {
                    var transition = graph.resume(slice);
                    parallel |= transition.wake() != null;
                    return transition;
                }
            }
            @Override public Integer result() { return graph.result().recipes().size(); }
            @Override public void close() { graph.close(); }
        };
        try (var scheduler = new PlanningScheduler(2, 1, 128, Long.MAX_VALUE)) {
            if (scheduler.submit(order, b).get(10, TimeUnit.SECONDS) != size || !order.parallel)
                throw new AssertionError("Missing parallel edge collection");
        }
        var report = b.algorithmMetrics();
        if (report.compilationTicks() == 0 ||
                report.algorithms().get("graph.compile").compilationTicks() != report.compilationTicks())
            throw new AssertionError("Graph compilation attributed to the wrong worker " + report);
    }
}
