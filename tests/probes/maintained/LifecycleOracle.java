// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
// Maintained from LifecycleOracle-5ee66ce1478b. The original source is unchanged.
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.Supplier;

public final class LifecycleOracle {
    private static PlanningBudget budget() {
        return new PlanningBudget(0, 20_000_000, 256L << 20, () -> false, System::nanoTime);
    }

    private static final class Work implements PlanningScheduler.Work<List<Integer>> {
        final AtomicIntegerArray calls;
        final int mode;
        final CountDownLatch started = new CountDownLatch(1);
        final AtomicBoolean release = new AtomicBoolean();
        final AtomicInteger closed = new AtomicInteger();
        CompletableFuture<List<Integer>> waiting;

        Work(int n, int mode) {
            calls = new AtomicIntegerArray(n);
            this.mode = mode;
        }

        private Integer run(PlanningBudget b, int id) {
            if (calls.incrementAndGet(id) != 1) throw new AssertionError("double work");
            started.countDown();
            while (mode >= 2 && !release.get()) {
                b.checkpoint();
                Thread.onSpinWait();
            }
            for (int k = 0; k < 100 + id * 17; k++) b.charge(1);
            if (mode == 1 && id == calls.length() / 2) throw new IllegalStateException("injected");
            return id;
        }

        public boolean advance(PlanningScheduler.Slice s) {
            if (waiting != null) return true;
            List<Supplier<Integer>> tasks = new ArrayList<>();
            for (int i = 0; i < calls.length(); i++) {
                int id = i;
                tasks.add(() -> run(s.budget(), id));
            }
            waiting = s.forkStealing(PlanningBudget.Phase.SOLVE, tasks);
            return false;
        }

        public CompletableFuture<?> waitingFor() { return waiting; }
        public List<Integer> result() { return waiting.join(); }
        public void close() { closed.incrementAndGet(); release.set(true); }
    }

    private static void ownership(int workers, int mode) throws Exception {
        var b = budget();
        var work = new Work(2 * workers, mode);
        try (var scheduler = new PlanningScheduler(workers, 8, 128, 1_000_000)) {
            var f = scheduler.submit(work, b);
            if (mode >= 2) {
                if (!work.started.await(3, TimeUnit.SECONDS)) throw new AssertionError("not started");
                if (mode == 2) f.cancel(false);
                else scheduler.close();
                work.release.set(true);
            }
            try {
                var value = f.get(5, TimeUnit.SECONDS);
                if (mode != 0) throw new AssertionError("failure lost");
                for (int i = 0; i < work.calls.length(); i++)
                    if (value.get(i) != i || work.calls.get(i) != 1) throw new AssertionError("lost/reordered task");
            } catch (ExecutionException | CancellationException e) {
                if (mode == 0) throw e;
            }
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (work.closed.get() == 0 && System.nanoTime() < deadline) Thread.onSpinWait();
            if (work.closed.get() != 1 || scheduler.peakActive() > workers) throw new AssertionError("dispose/worker limit");
        }
        if (b.reservedBytes() != 0) throw new AssertionError("scheduler budget leak");
    }

    private static void stockScope() {
        var compiler = new GraphCompiler<>(List.of(
                new GraphRecipe<>("a", "a", List.of(new GraphRecipe.Slot<>("A", 1)), Map.of("Q", 1L)),
                new GraphRecipe<>("b", "b", List.of(new GraphRecipe.Slot<>("A", 1)), Map.of("Q", 2L))));
        var cache = new CountSessions();
        var b = budget();
        try (var first = RecipeCountModel.create(compiler, "Q", 1, Map.of("A", 1L), Map.of(), Set.of(), Set.of(), false, b)) {
            var conflict = CountSessionBudgetTest.conflict(first);
            cache.remember(first, CountSessionBudgetTest.evidence(first, conflict), b);
            if (CountReceiptChecks.replay(cache, first, b).isEmpty()) throw new AssertionError("session not retained");
        }
        for (long stock : new long[]{0, 1, 2, 10}) {
            try (var next = RecipeCountModel.create(compiler, "Q", 1, Map.of("A", stock), Map.of(), Set.of(), Set.of(), false, b)) {
                boolean reused = !CountReceiptChecks.replay(cache, next, b).isEmpty();
                if (reused != (stock <= 1)) throw new AssertionError("stale assumptions reused " + stock);
            }
        }
        if (b.reservedBytes() != 0) throw new AssertionError("session leak");
    }

    private static void cancellation() {
        var one = BigInteger.ONE;
        var rows = List.of(new ExactLinearProgram.Constraint(Map.of(0, one, 1, one), BigInteger.valueOf(12)),
                new ExactLinearProgram.Constraint(Map.of(0, one), BigInteger.valueOf(8)),
                new ExactLinearProgram.Constraint(Map.of(1, one), BigInteger.valueOf(8)));
        BigInteger[] obj = {one, one};
        int cancelled = 0;
        for (int cutoff = 1; cutoff < 384; cutoff++) {
            var count = new AtomicInteger();
            var armed = new AtomicBoolean();
            int limit = cutoff;
            var b = new PlanningBudget(0, 20_000_000, 256L << 20,
                    () -> armed.get() && count.incrementAndGet() >= limit, System::nanoTime);
            try (var lp = new ExactRevisedProgram(2, rows, obj, b)) {
                while (!lp.step()) {}
                try (var basis = lp.snapshot()) {
                    armed.set(true);
                    var next = new ArrayList<>(rows);
                    next.add(new ExactLinearProgram.Constraint(Map.of(0, one), BigInteger.TWO));
                    try (var hot = new ExactLinearProgram(2, next, obj, b, basis, true)) {
                        while (!hot.step()) {}
                        try (var held = hot.takeBasis()) {}
                    } catch (PlanningBudget.Exhausted | CancellationException stopped) {
                        cancelled++;
                    }
                }
            }
            if (b.reservedBytes() != 0) throw new AssertionError("sparse warm cancellation leaked " + cutoff);
        }
        if (cancelled == 0) throw new AssertionError("no injected cancellation reached the solver");
        System.out.println("PASS lifecycle and sparse warm cancellation boundaries=" + cancelled);
    }

    public static void main(String[] args) throws Exception {
        for (int workers : new int[]{1, 4, 8, 16})
            for (int mode = 0; mode < 4; mode++) ownership(workers, mode);
        stockScope();
        cancellation();
    }
}
