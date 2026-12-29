// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

/** Receive a settled parallel batch on a serial continuation of the same public compilation. */
public final class ParallelEdgeHandoffTest {
    private static final int N = 512;

    private static final class Fault implements BooleanSupplier {
        volatile GraphCompilation<String> owner;
        final Throwable problem;
        final AtomicBoolean fired = new AtomicBoolean();
        Fault(String mode) {
            problem = mode.endsWith("Limit") ? new PlanningBudget.Exhausted(PlanningBudget.Limit.MEMORY_LIMIT)
                    : mode.endsWith("Cancel") ? new CancellationException("edge")
                    : mode.endsWith("Fatal") ? new LinkageError("edge")
                    : mode.endsWith("Fault") ? new IllegalArgumentException("edge") : null;
        }
        public boolean getAsBoolean() {
            if (problem == null || fired.get() || owner == null) return false;
            // Only a live parallel batch can report its dependency. Read after
            // the fork publishes ownership, before either serial join path.
            synchronized (owner) {
                var pending = owner.waitingFor();
                if (pending == null || pending.isDone() || !fired.compareAndSet(false, true)) return false;
                if (problem instanceof Error error) throw error;
                throw (RuntimeException) problem;
            }
        }
    }

    private static PlanningBudget budget(BooleanSupplier cancelled, PlanningMemory memory) {
        return new PlanningBudget(0, 100_000, 100_000, 0, 8L << 20,
                cancelled, System::nanoTime).memory(memory);
    }

    private static boolean ring(GraphCompiler.Compiled<String> result) {
        return result != null && result.recipes().size() == N && result.regions().size() == 1
                && result.regions().get(0).cyclic() && result.regions().get(0).recipes().size() == N;
    }

    private static void run(String mode) throws Exception {
        List<GraphRecipe<String>> recipes = new ArrayList<>();
        for (int i = 0; i < N; ++i)
            recipes.add(new GraphRecipe<>("r" + i, "r" + i, List.of(new GraphRecipe.Slot<>("m" + i, 1)),
                    Map.of("m" + ((i + 1) % N), 1L)));
        var compiler = new GraphCompiler<>(recipes);
        var memory = new PlanningMemory(8L << 20);
        var fault = new Fault(mode);
        var b = budget(fault, memory);
        var graph = compiler.begin("m0", Map.of(), Set.of(), b);
        fault.owner = graph;
        var scheduled = mode.startsWith("scheduled");
        var transfer = new CompletableFuture<CompletableFuture<?>>();
        var done = new CompletableFuture<Void>();
        var wrapper = new PlanningScheduler.Work<GraphCompiler.Compiled<String>>() {
            public boolean advance(PlanningScheduler.Slice slice) {
                if (transfer.isDone()) {
                    done.join();
                    return true;
                }
                if (graph.advance(slice)) throw new AssertionError("no parallel batch");
                var pending = graph.waitingFor();
                if (pending != null) transfer.complete(pending);
                return false;
            }
            public CompletableFuture<?> waitingFor() { return transfer.isDone() ? done : null; }
            public GraphCompiler.Compiled<String> result() { return graph.result(); }
            public void close() { graph.close(); }
        };
        GraphCompiler.Compiled<String> first = null;
        Throwable observed = null, received = null;
        try (var scheduler = new PlanningScheduler(2, 1, 128, 10_000_000L)) {
            var future = scheduler.submit(scheduled ? graph : wrapper, b);
            if (!scheduled) {
                var signal = transfer.get(5, TimeUnit.SECONDS);
                // Only transfer control after both suppliers finish. The dependency is a readiness signal.
                var settled = signal.handle((v, error) -> PlanRetention.cause(error)).get(5, TimeUnit.SECONDS);
                if (settled != fault.problem) throw new AssertionError("unexpected worker outcome", settled);
                try (var timing = b.work(b.phase())) {
                    while (!(mode.startsWith("null") ? graph.step(null) : graph.step())) {}
                } catch (Throwable failure) {
                    received = PlanRetention.cause(failure);
                }
                if (received == null) done.complete(null);
                else done.completeExceptionally(received);
            }
            try { first = future.get(5, TimeUnit.SECONDS); }
            catch (CancellationException | ExecutionException failure) { observed = PlanRetention.cause(failure); }
            if (scheduler.pendingRequests() != 0 || memory.used() != 0 || b.reservedBytes() != 0)
                throw new AssertionError("retirement failed");
        }
        var cache = compiler.cacheMetrics().caches().get("topology");
        var b2 = budget(() -> false, memory);
        GraphCompiler.Compiled<String> again;
        try { again = compiler.compile("m0", Map.of(), Set.of(), b2); }
        finally { b2.closeMemory(); }
        if (fault.fired.get() != (fault.problem != null) || (!scheduled && received != fault.problem)
                || observed != fault.problem || (fault.problem == null ? !ring(first) : first != null || cache.entries() != 0)
                || !ring(again) || b2.reservedBytes() != 0 || memory.used() != 0)
            throw new AssertionError("lost original dependency or published a broken cycle");
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 0) args = "scheduled manual null scheduledFault scheduledLimit scheduledCancel scheduledFatal manualFault manualLimit manualCancel manualFatal nullFault nullLimit nullCancel nullFatal".split(" ");
        for (String mode : args) run(mode);
    }
}
