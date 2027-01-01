// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.List;
import java.util.concurrent.*;

/** Hard signals from abandoned buffers must be noticed even on unrelated waits. */
public final class ParkedReleaseTest {
    enum Mode { NORMAL, CANCEL, CONFLICT, ERROR }

    private static void fence(PlanningScheduler scheduler) throws Exception {
        var turn = new PlanningScheduler.Work<Boolean>() {
            public boolean advance(PlanningScheduler.Slice slice) { return true; }
            public Boolean result() { return true; }
        };
        scheduler.submit(turn, new PlanningBudget(0, 100, () -> false)).get(5, TimeUnit.SECONDS);
    }

    private static boolean run(boolean park, Mode mode) throws Exception {
        Throwable signal = switch (mode) {
            case NORMAL -> null;
            case CANCEL -> new CancellationException("abandoned buffer");
            case CONFLICT -> new PlanChannel.Conflict();
            case ERROR -> new AssertionError("abandoned buffer");
        };
        var memory = new PlanningMemory(2048);
        var budget = new PlanningBudget(0, 100, () -> false).memory(memory);
        var unrelated = new CompletableFuture<Void>();
        var entered = new CountDownLatch(1);
        var job = new PlanningScheduler.Work<Integer>() {
            int calls, reads, closes;
            public boolean advance(PlanningScheduler.Slice slice) {
                if (++calls > 1) {
                    budget.charge(1);
                    return true;
                }
                budget.reserve(128);
                var batch = slice.fork(List.of(() -> 1));
                slice.releaseAfter(batch, () -> {
                    budget.release(128);
                    entered.countDown();
                    if (signal instanceof Error error) throw error;
                    if (signal instanceof RuntimeException cancellation) throw cancellation;
                });
                return false;
            }
            public CompletableFuture<?> waitingFor() { return park ? unrelated : null; }
            public Integer result() { reads++; return 37; }
            public void close() { closes++; }
        };
        try (var pool = new PlanningScheduler(1, 3, 64, 10_000_000)) {
            var answer = pool.submit(job, budget);
            if (!entered.await(5, TimeUnit.SECONDS)) throw new AssertionError("release missing");
            // One worker. Both markers run after the callback and its immediate wake-up.
            fence(pool);
            fence(pool);
            boolean early = answer.isDone();
            unrelated.complete(null); // bounded cleanup on an unfixed build
            Throwable failed = null;
            Integer delivered = null;
            try { delivered = answer.get(5, TimeUnit.SECONDS); }
            catch (ExecutionException | CancellationException failure) { failed = PlanRetention.cause(failure); }
            boolean ok = failed == signal && job.closes == 1 && memory.used() == 0 &&
                    budget.reservedBytes() == 0 && early == (!park || signal != null) &&
                    (signal == null ? Integer.valueOf(37).equals(delivered) && job.calls == 2 &&
                            job.reads == 1 && budget.searchWork() == 1 :
                            delivered == null && job.calls == 1 && job.reads == 0 && budget.searchWork() == 0);
            System.out.println("park=" + park + " mode=" + mode + " doneBeforeResume=" + early +
                    " callbacks=" + job.calls + "/" + job.reads + " work=" + budget.searchWork() +
                    " failure=" + failed + " ok=" + ok);
            return ok;
        } finally { unrelated.complete(null); }
    }

    public static void main(String[] args) throws Exception {
        int failed = 0;
        for (boolean park : new boolean[]{false, true})
            for (Mode mode : Mode.values()) if (!run(park, mode)) failed++;
        if (failed != 0) throw new AssertionError(failed + " release signal(s) ignored until terminal");
    }
}
