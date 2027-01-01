// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

/** Retirement with both queued and already running partitions on a separate account. */
public final class BorrowedRetireTest {
    static void run(String mode) throws Exception {
        var pool = new PlanningMemory(512);
        var root = new PlanningBudget(0, 100_000, () -> false).memory(pool);
        var borrowed = new PlanningBudget(0, 100_000, () -> false).memory(pool);
        var stage = mode.startsWith("same") ? root :
                mode.startsWith("linked") ? root.reviewAttempt(() -> false) : borrowed;
        boolean steal = mode.contains("Steal");
        boolean success = mode.endsWith("Ok"), limited = mode.endsWith("Limit");
        boolean ordinary = mode.endsWith("Stop") || mode.endsWith("Fatal");
        var started = new AtomicInteger();
        boolean running = mode.contains("Running");
        var entered = new CompletableFuture<Void>();
        var closed = new AtomicInteger();
        RuntimeException fault = ordinary ? new IllegalStateException("owner") :
                limited ? new PlanningBudget.Exhausted(PlanningStatus.Stop.SEARCH_LIMIT) :
                new PlanningFailure(PlanningStatus.unresolved(PlanningStatus.Model.COMPLETE), "owner");
        var host = new PlanningScheduler.Work<Integer>() {
            CompletableFuture<?> pending;
            public PlanningBudget activeBudget() { return stage; }
            public boolean advance(PlanningScheduler.Slice slice) {
                if (slice.budget() != stage) throw new AssertionError("different stage");
                stage.reserve(32);
                Supplier<Integer> partition = () -> {
                    started.incrementAndGet();
                    if (running) {
                        entered.complete(null);
                        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
                        while (true) {
                            try { root.checkpoint(); }
                            catch (CancellationException stopped) { break; }
                            if (System.nanoTime() >= deadline) throw new AssertionError("owner did not stop");
                            java.util.concurrent.locks.LockSupport.parkNanos(100_000L);
                        }
                        if (pool.used() != 32 || closed.get() != 0) throw new AssertionError("premature release");
                        stage.checkpoint();
                        throw new AssertionError("borrowed partition survived owner failure");
                    }
                    if (mode.endsWith("Fatal")) throw new AssertionError("retired work ran");
                    return 17;
                };
                pending = steal ? slice.forkStealing(PlanningBudget.Phase.SOLVE, List.of(partition, partition)) :
                        slice.fork(List.of(partition));
                if (running) entered.orTimeout(3, TimeUnit.SECONDS).join();
                if (!success) throw fault;
                return true;
            }
            public Integer result() { return started.get(); }
            public Integer limited(PlanningBudget.Exhausted stop) {
                if (stop != fault) throw new AssertionError("wrong exhaustion");
                return started.get();
            }
            public void close() {
                closed.incrementAndGet();
                if (pending == null || !pending.isDone() || pool.used() != 32) throw new AssertionError("early release");
                stage.release(32);
            }
        };
        int expected = success || limited ? (steal ? 2 : 1) : running ? 1 : 0;
        try (var poolOwner = new PlanningScheduler(running ? 2 : 1, 1, 32, 10_000_000L)) {
            Throwable failure = null;
            Integer answer = null;
            try { answer = poolOwner.submit(host, root).get(5, TimeUnit.SECONDS); }
            catch (ExecutionException ex) { failure = ex.getCause(); }
            catch (CancellationException ex) { failure = ex; }
            if (success || limited) {
                if (failure != null || answer == null || answer != expected) throw new AssertionError(mode, failure);
            } else if (failure != fault) throw new AssertionError("owner fault replaced", failure);
            if (started.get() != expected || closed.get() != 1 || pool.used() != 0 || stage.reservedBytes() != 0 ||
                    poolOwner.pendingRequests() != 0) throw new AssertionError("post-retirement partition or bad release");
            // A cancellation fence belongs to the job. The independent budget is still caller-owned.
            borrowed.checkpoint();
            borrowed.reserve(1);
            borrowed.release(1);
        } finally { borrowed.closeMemory(); }
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 0) for (var mode : args) run(mode);
        else for (var stage : List.of("same","linked","borrowed"))
            for (var method : List.of("","Steal"))
                for (var finish : List.of("Ok","Limit","Stop","Unknown","Fatal","RunningStop", "RunningUnknown"))
                    run(stage + method + finish);
    }
}
