// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** Run in its own JVM. A single worker crosses a deterministic ownership boundary. */
public final class JitBudgetLifecycleTest {
    private static final long POOL = 64L << 20;
    private static final class Gate {
        final AtomicBoolean armed = new AtomicBoolean();
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        void touch() {
            if (!armed.compareAndSet(true, false)) return;
            entered.countDown();
            try {
                check(release.await(10, TimeUnit.SECONDS), "owner did not release worker");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError(e);
            }
        }
    }
    private static final class Key {
        final int id;
        final Gate gate;
        Key(int id, Gate gate) { this.id = id; this.gate = gate; }
        public int hashCode() { gate.touch(); return id; }
        public boolean equals(Object o) { return this == o; }
    }
    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
    private static void available(long bytes) {
        check(JitOptimizer.Budget.available(bytes) && !JitOptimizer.Budget.available(bytes + 1),
                "expected " + bytes + " available");
    }
    private static PlanStep.Sequence body(int copies) {
        var steps = new ArrayList<PlanStep>();
        for (int i = 0; i < copies; i++) {
            steps.add(new PlanStep.Batch("a", 1));
            steps.add(new PlanStep.Batch("b", 1));
        }
        return new PlanStep.Sequence(steps);
    }
    private static <K> Map<String, GraphRecipe<K>> recipes(K x, K y, long unit) {
        return Map.of("a", new GraphRecipe<>("a", "a/" + unit, List.of(new GraphRecipe.Slot<>(x, unit)), Map.of(y, 1L)),
                "b", new GraphRecipe<>("b", "b/" + unit, List.of(new GraphRecipe.Slot<>(y, 1)), Map.of(x, unit)));
    }
    private static void active(boolean wide) throws Exception {
        available(POOL);
        var gate = new Gate();
        var optimizer = new JitOptimizer<>(recipes(new Key(1, gate), new Key(2, gate), 1L));
        var slot = optimizer.register(body(1), wide ? 128L : 0L);
        var queue = new ArrayDeque<Runnable>();
        var other = new JitOptimizer.Budget();
        // Four short ports plus construction overhead. Leave exactly one
        // full grant so early cancellation cannot hide a released lease.
        long slice = wide ? 512L << 10 : 24L << 10;
        var thread = Executors.newSingleThreadExecutor();
        try {
            check(other.reserve(POOL - slice), "fixture reservation");
            check(optimizer.request(queue::addLast, 0, true, true, null), "submit");
            var callback = queue.removeFirst();
            gate.armed.set(true);
            var stopped = thread.submit(callback);
            check(gate.entered.await(10, TimeUnit.SECONDS), "worker never reached funded access");
            available(0);
            optimizer.invalidate();
            optimizer.invalidate();
            available(0);
            gate.release.countDown();
            stopped.get(10, TimeUnit.SECONDS);
            available(slice);
            callback.run();
            optimizer.onPoll();
            check(optimizer.metrics().installed() == 0 && slot.program == null && slot.proof == null, "stale installation");
            available(slice);
        } finally {
            gate.release.countDown();
            thread.shutdownNow();
            check(thread.awaitTermination(10, TimeUnit.SECONDS), "worker retirement");
            optimizer.retire(slot);
            other.run();
        }
        available(POOL);
    }

    private static void continuation() {
        var optimizer = new JitOptimizer<>(recipes("X", "Y", 1L));
        var slot = optimizer.register(body(2048), 4L);
        var queue = new ArrayDeque<Runnable>();
        try {
            check(optimizer.request(queue::addLast, 0, true, true, queue::add), "submit wide");
            queue.removeFirst().run();
            check(queue.size() == 1 && optimizer.diagnostics().residentBytes() > 0, "expected a detached continuation");
            optimizer.invalidate();
            available(POOL);
            var stale = queue.removeFirst();
            stale.run();
            stale.run();
            optimizer.onPoll();
            check(queue.isEmpty() && optimizer.metrics().installed() == 0, "continued after cancellation");
            available(POOL);
        } finally {
            optimizer.retire(slot);
        }
    }

    private static void cache() {
        var shared = body(1);
        var bindings = recipes("X", "Y", 1L);
        var a = new JitOptimizer<>(bindings);
        var b = new JitOptimizer<>(bindings);
        var c = new JitOptimizer<>(recipes("X", "Y", 2L));
        var sa = a.register(shared, 0);
        var sb = b.register(shared, 0);
        var sc = c.register(shared, 0);
        try {
            for (var optimizer : List.of(a, b, c)) {
                check(optimizer.request(Runnable::run, 0, true, true, null), "submit cache");
                optimizer.onPoll();
            }
            check(sa.program != null && sa.program == sb.program && b.diagnostics().cacheHits() == 1, "missed immutable cache");
            check(sc.program != null && sa.program != sc.program && c.diagnostics().cacheHits() == 0, "stale binding reuse");
            check(sa.program.original().limit(10, k -> k.equals("X") ? 4 : 0) == 4, "original certificate");
            check(sc.program.original().limit(10, k -> k.equals("X") ? 4 : 0) == 2, "rebound certificate");
            a.invalidate();
            check(sb.program != null && sb.program.original().limit(10, k -> k.equals("X") ? 4 : 0) == 4,
                    "cancelled a separate cache owner");
            available(POOL - b.diagnostics().residentBytes() - c.diagnostics().residentBytes());
        } finally {
            a.retire(sa);
            b.retire(sb);
            c.retire(sc);
        }
        available(POOL);
    }

    private static void pressuredResume() {
        var optimizer = new JitOptimizer<>(recipes("X", "Y", 1L));
        var large = optimizer.register(body(4096), 8);
        var other = new JitOptimizer.Budget();
        try {
            check(optimizer.request(Runnable::run, 0, true, true, null), "first wide slice");
            optimizer.onPoll();
            long saved = optimizer.diagnostics().residentBytes();
            long room = 24L << 10;
            check(saved > 0 && large.proof == null && other.reserve(POOL - saved - room), "partial factorization");
            check(optimizer.request(Runnable::run, 1, true, true, null), "detect pressure");
            optimizer.onPoll();
            check(optimizer.diagnostics().memoryBackoffs() == 1 &&
                    optimizer.diagnostics().residentBytes() == saved, "lost checkpoint");
            available(room);
            check(!optimizer.request(Runnable::run, 2, true, true, null), "retry without memory");
            var small = optimizer.register(body(1), 0);
            check(optimizer.request(Runnable::run, 2, true, true, null), "starved smaller sibling");
            optimizer.onPoll();
            check(small.program != null, "uninstalled smaller sibling");
            optimizer.retire(small);
            available(room);
            // Restore a fraction of the usual wide grant. Complete the
            // saved factorization before the original full grant fits.
            other.release(96L << 10);
            for (int i = 0; i < 64 && large.proof == null; i++) {
                check(optimizer.request(Runnable::run, 2, true, true, null), "no resume");
                optimizer.onPoll();
                available((120L << 10) + saved - optimizer.diagnostics().residentBytes());
            }
            check(large.proof != null && large.unit.children().size() == 2, "lost primitive period");
            check(optimizer.diagnostics().memoryBackoffs() == 1, "spurious retries");
        } finally {
            optimizer.invalidate();
            other.run();
        }
        available(POOL);
    }

    private static void prefetch() {
        var optimizer = new JitOptimizer<>(recipes("X", "Y", 1L));
        var queue = new ArrayDeque<Runnable>();
        int regions = 32;
        for (int i = 0; i < regions; i++) optimizer.register(body(1), 0);
        try {
            while (optimizer.request(queue::addLast, 0, true, true, null)) {}
            int concurrent = queue.size();
            check(concurrent > 1 && concurrent < regions, "unbounded worker queue");
            while (!queue.isEmpty()) {
                queue.removeLast().run();
                optimizer.onPoll();
                optimizer.request(queue::addLast, 1, true, true, null);
                check(queue.size() <= concurrent, "unbounded worker queue");
                available(POOL - optimizer.diagnostics().residentBytes());
            }
            check(optimizer.metrics().installed() == regions && optimizer.idle(), "installed work blocked fresh tasks");
        } finally {
            optimizer.invalidate();
        }
        available(POOL);
    }

    private static void slicedGuards() {
        var inputs = new ArrayList<GraphRecipe.Slot<String>>();
        var outputs = new java.util.LinkedHashMap<String, Long>();
        for (int i = 0; i < 1024; i++) {
            String key = "tool" + i;
            inputs.add(new GraphRecipe.Slot<>(key, 1));
            outputs.put(key, 1L);
        }
        var rules = Map.of("a", new GraphRecipe<>("a", "a", inputs, Map.of("mid", 1L)),
                "b", new GraphRecipe<>("b", "b", List.of(new GraphRecipe.Slot<>("mid", 1)), outputs));
        var word = body(1);
        var reference = new JitWideAnalysis<>(word, rules, 8, Map.of());
        while (!reference.advance(Long.MAX_VALUE, () -> false)) {}
        var optimizer = new JitOptimizer<>(rules);
        var slot = optimizer.register(word, 8);
        var other = new JitOptimizer.Budget();
        try {
            long grant = 32L << 10;
            check(other.reserve(POOL - grant), "wide pressure");
            long held = 0;
            for (int i = 0; i < 128 && slot.proof == null; i++) {
                check(optimizer.request(Runnable::run, i, true, true, null), "sliced guards");
                optimizer.onPoll();
                long next = optimizer.diagnostics().residentBytes();
                long growth = next - held;
                check(growth <= grant, "exceeded per-slice lease");
                available(grant - growth);
                if (growth > 0) other.release(growth);
                held = next;
            }
            check(slot.proof != null && optimizer.diagnostics().memoryBackoffs() == 0, "failed to finish guard pass");
            check(slot.proof.bytes() == reference.result().bytes() &&
                    slot.proof.limit(8, key -> 8, 8) == reference.result().limit(8, key -> 8, 8),
                    "guard or transfer bound lost at a memory yield");
        } finally {
            optimizer.invalidate();
            other.run();
        }
        available(POOL);
    }

    public static void main(String[] args) throws Exception {
        active(false);
        System.out.println("PASS active narrow");
        active(true);
        System.out.println("PASS active wide");
        continuation();
        System.out.println("PASS stale continuation");
        cache();
        System.out.println("PASS cache isolation");
        pressuredResume();
        System.out.println("PASS pressured resume");
        prefetch();
        System.out.println("PASS bounded prefetch");
        slicedGuards();
        System.out.println("PASS sliced guards");
    }
}
