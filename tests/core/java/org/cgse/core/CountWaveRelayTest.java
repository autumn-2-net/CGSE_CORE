// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static org.cgse.core.CountAnytimeTest.check;

/** A drain may close the order, but cannot spend another producer's turn on a new wave. */
public final class CountWaveRelayTest {
    private static final long LIMIT = 1_000_000;

    private static PlanningBudget budget() {
        return new PlanningBudget(0, LIMIT, LIMIT, 0, 64L << 20, () -> false, System::nanoTime);
    }

    private static void drain(boolean terminal, boolean atLimit) throws Exception {
        var b = budget();
        var cohort = CountAnytimeParallelTest.competing(b, i -> "k" + i, true, false);
        var counts = cohort.owner;
        int quantum = terminal ? 4096 : 1;
        var work = new PlanningScheduler.Work<Boolean>() {
            int calls;
            public boolean advance(PlanningScheduler.Slice slice) {
                if (++calls == 1) {
                    check(!cohort.advance(slice) && counts.waitingFor() != null, "no physical worker wave");
                    return false;
                }
                check(calls == 2 && counts.waitingFor().isDone(), "spurious or premature wake");
                if (atLimit) {
                    // Workers have drained. Fill exactly the remaining permitted
                    // service without trying another mathematical search step.
                    long remaining = LIMIT * PlanningBudget.WORK_SCALE - b.searchTicks();
                    var unit = PlanningBudget.Operation.SCAN;
                    b.operations(unit, 0, Math.toIntExact(remaining / unit.ticks));
                    check(!b.workRejected() && b.searchWork() == LIMIT, "boundary setup");
                }
                boolean done = counts.step(slice);
                check(counts.waitingFor() == null, "harvesting launched another wave without winning service");
                check(done == terminal, "wrong result at the handoff");
                var plan = counts.result();
                check((plan != null) == terminal && !counts.infeasible(), "wrong publication on drain");
                if (terminal) {
                    PlanVerifier.verify(plan);
                    PlanVerifier.verifyRuntimeInventory(plan);
                } else if (atLimit) {
                    try {
                        counts.step(slice);
                        throw new AssertionError("unearned continuation after the handoff");
                    } catch (PlanningBudget.Exhausted expected) {
                        check(expected.limit() == PlanningBudget.Limit.SEARCH_LIMIT, "wrong stop");
                    }
                }
                if (atLimit) check(!b.workRejected(), "handoff attempted a debit past the limit");
                return true;
            }
            public CompletableFuture<?> waitingFor() { return counts.waitingFor(); }
            public Boolean result() { return calls == 2; }
            public void close() { cohort.close(); }
        };
        try (var scheduler = new PlanningScheduler(2, 1, quantum, TimeUnit.SECONDS.toNanos(10))) {
            check(scheduler.submit(work, b).get(15, TimeUnit.SECONDS), "join required a redundant turn");
        } finally { cohort.close(); }
        check(b.reservedBytes() == 0, "wave storage not released");
    }

    private static void rejected() throws Exception {
        var b = budget();
        var cohort = CountAnytimeParallelTest.competing(b, i -> "k" + i, true, false);
        var counts = cohort.owner;
        var started = new AtomicInteger();
        var work = new PlanningScheduler.Work<Boolean>() {
            public boolean advance(PlanningScheduler.Slice slice) {
                // One worker is here. Fill the pending queue without touching scheduler fields.
                Supplier<Boolean> queued = () -> { started.incrementAndGet(); return true; };
                int accepted = 0;
                for (;;) {
                    var task = slice.fork(List.of(queued));
                    if (task.isCompletedExceptionally()) {
                        try { task.join(); throw new AssertionError("lost rejection"); }
                        catch (CompletionException e) {
                            check(PlanRetention.cause(e) instanceof RejectedExecutionException, "wrong queue failure");
                        }
                        break;
                    }
                    accepted++;
                    check(!task.isDone() && accepted < 100, "a queued supplier ran inline or the queue was unbounded");
                }
                check(accepted > 0 && started.get() == 0, "no queued competition");
                check(!cohort.advance(slice) && counts.waitingFor().isCompletedExceptionally(),
                        "rejected fork was published as an accepted one");
                try {
                    counts.step(slice);
                    throw new AssertionError("a rejected supplier silently became a conclusion");
                } catch (RuntimeException e) {
                    check(PlanRetention.cause(e) instanceof RejectedExecutionException, "rejection changed on join");
                }
                check(counts.waitingFor() == null && counts.result() == null && !counts.infeasible(),
                        "rejected candidate published a plan or proof");
                return true;
            }
            public Boolean result() { return started.get() > 0; }
            public void close() { cohort.close(); }
        };
        try (var scheduler = new PlanningScheduler(1, 1, 256, TimeUnit.SECONDS.toNanos(10))) {
            check(scheduler.submit(work, b).get(15, TimeUnit.SECONDS), "did not drain queued siblings");
        } finally { cohort.close(); }
        check(b.reservedBytes() == 0, "failed submission leaked storage");
    }

    private static void auxiliary() throws Exception {
        var b = budget();
        var cohort = CountAnytimeParallelTest.competing(b, i -> "k" + i, true, false);
        var executor = Executors.newSingleThreadExecutor();
        try (cohort; var service = new CountTreeService(b)) {
            long before = b.searchWork();
            var deferred = cohort.proposals.get(0);
            var fresh = cohort.proposals.get(1);
            deferred.deferredVisit = true;
            executor.submit(() -> {
                b.dispatch(99); // Not part of either branch.
                deferred.run(List.of(), List.of(), List.of(), null, () -> { b.dispatch(3); return true; });
            }).get();
            service.collect(deferred);
            service.collect(deferred);
            check(!service.preferContinuation(true, true), "auxiliary-only continuation took the next turn twice");
            fresh.run(List.of(), List.of(), List.of(), null, () -> { b.dispatch(4); return true; });
            service.collect(fresh);
            check(service.preferContinuation(true, true), "service duplicated or pre-visit worker history included");
            // A parked class cannot accumulate service it could never use.
            // Repay a single visit after waking, rather than the entire gap.
            check(!service.preferContinuation(true, false), "selected a sleeping continuation");
            fresh.run(List.of(), List.of(), List.of(), null, () -> { b.dispatch(1024); return true; });
            service.collect(fresh);
            check(service.preferContinuation(true, true), "newly runnable peer starved");
            deferred.run(List.of(), List.of(), List.of(), null, () -> { b.dispatch(2); return true; });
            service.collect(deferred);
            check(!service.preferContinuation(true, true), "sleeper inherited a catch-up budget");

            // Sleeping and waking must also preserve an outstanding overrun.
            check(!service.preferContinuation(true, false), "slept with debt");
            check(!service.preferContinuation(true, true), "lost overrun on wake");
            check(service.work() == 0 && b.searchWork() == before, "dispatch consumed mathematical work");
        } finally { executor.shutdownNow(); }
        check(b.reservedBytes() == 0, "receipt check leaked storage");
    }

    public static void main(String[] args) throws Exception {
        for (String mode : args.length == 0 ? new String[]{"terminal", "terminal-boundary", "rejected", "drain",
                "drain-boundary", "auxiliary"} : args) {
            switch (mode) {
                case "terminal", "terminal-boundary" -> drain(true, mode.endsWith("-boundary"));
                case "drain", "drain-boundary" -> drain(false, mode.endsWith("-boundary"));
                case "rejected" -> rejected();
                case "auxiliary" -> auxiliary();
                default -> throw new IllegalArgumentException(mode);
            }
            System.out.println(mode + " passed");
        }
    }
}
