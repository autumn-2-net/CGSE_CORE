// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;
import java.util.concurrent.*;

/** Closing an optional compiler may not cancel the live parent or charge queued work. */
public final class ClosedGraphEdgesTest {
    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static void waitForGate(CountDownLatch gate) {
        try { require(gate.await(10, TimeUnit.SECONDS), "gate timed out"); }
        catch (InterruptedException failure) { throw new AssertionError(failure); }
    }

    private enum Mode { LIVE, STOP_ATTEMPT, USER_CANCEL, FATAL, LOCAL_CLOSE }

    private static void run(Mode mode) throws Exception {
        var memory = new PlanningMemory(64L << 20);
        var budget = new PlanningBudget(0, 1_000_000, 1_000_000, 0, 64L << 20,
                () -> false, () -> 0L, true).memory(memory);
        var catalog = new ArrayList<GraphRecipe<String>>();
        for (int i = 1; i <= 512; ++i)
            catalog.add(new GraphRecipe<>("r" + i, "r" + i,
                    List.of(new GraphRecipe.Slot<>("m" + (i - 1), 1)), Map.of("m" + i, 1L)));
        var graph = new GraphCompiler<>(catalog).begin("m512", Map.of(), Set.of(), budget);
        var occupied = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var fatal = new AssertionError("worker");
        var job = new PlanningScheduler.Work<Boolean>() {
            long before;
            boolean read;

            public boolean advance(PlanningScheduler.Slice slice) {
                // Both workers remain occupied until the compiler has been closed.
                slice.fork(List.of(() -> {
                    occupied.countDown();
                    waitForGate(release);
                    if (mode == Mode.FATAL) throw fatal;
                    return true;
                }));
                try {
                    waitForGate(occupied);
                    for (int i = 0; graph.waitingFor() == null; ++i)
                        require(i < 100_000 && !graph.step(slice), "no edge wave");
                    require(!graph.waitingFor().isDone(), "edge wave ran too early");
                    if (mode == Mode.STOP_ATTEMPT) budget.stopAttempt();
                    if (mode != Mode.LIVE) graph.close();
                    before = budget.compilationWork();
                    if (mode == Mode.USER_CANCEL) budget.cancel();
                    return true;
                } finally {
                    release.countDown();
                }
            }

            public Boolean result() { read = true; return true; }
            public void close() { graph.close(); }
        };

        Throwable failed = null;
        try (var pool = new PlanningScheduler(2, 2, 100_000, 1_000_000_000L)) {
            var answer = pool.submit(job, budget);
            try { require(answer.get(15, TimeUnit.SECONDS), "false parent result"); }
            catch (CancellationException stop) { failed = stop; }
            catch (ExecutionException wrapped) { failed = wrapped.getCause(); }
        } finally { release.countDown(); }
        var spent = budget.compilationWork() - job.before;
        System.out.println(mode + " parentResultRead=" + job.read + " afterClose=" + spent +
                " localBytes=" + budget.reservedBytes() + " globalBytes=" + memory.used() + " failure=" + failed);
        require(memory.used() == 0 && budget.reservedBytes() == 0, "graph not drained");
        if (mode == Mode.USER_CANCEL) require(failed instanceof CancellationException && !job.read, "lost cancellation");
        else if (mode == Mode.FATAL) require(failed == fatal && !job.read, "lost fatal");
        else require(failed == null && job.read, "closed compiler poisoned parent " + failed);
        if (mode == Mode.LIVE) require(spent > 0, "live workers did nothing");
        else if (mode != Mode.FATAL) require(spent == 0, "queued edge compilation charged after close");
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 0) for (var mode : Mode.values()) run(mode);
        else for (String arg : args) run(Mode.valueOf(arg));
    }
}
