// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.Supplier;

/** A known explicit cancellation must short-circuit both cancellation suppliers. */
public final class BorrowedSignalTest {
    static void test(String mode) throws Exception {
        var pool = new PlanningMemory(128);
        var sponsor = new PlanningBudget(0, 1_000, () -> false).memory(pool);
        var first = new AtomicInteger();
        var next = new AtomicInteger();
        var late = new AtomicInteger();
        var closes = new AtomicInteger();
        var stage = new PlanningBudget(0, 1_000, () -> {
            if (sponsor.explicitlyCancelled()) {
                late.incrementAndGet();
                if (mode.endsWith("Fault")) throw new AssertionError("callback sampled after explicit cancellation");
            }
            return false;
        }).memory(pool);
        var real = mode.startsWith("live");
        var control = mode.startsWith("ok");
        var owner = new PlanningScheduler.Work<Integer>() {
            CompletableFuture<List<Integer>> join;
            public PlanningBudget activeBudget() { return stage; }
            public boolean advance(PlanningScheduler.Slice slice) {
                if (join != null) return true;
                stage.reserve(32);
                Supplier<Integer> a = () -> {
                    first.incrementAndGet();
                    if (mode.startsWith("root")) sponsor.cancel();
                    if (mode.startsWith("stage")) stage.cancel();
                    if (real) throw new AssertionError("independent live failure");
                    return 17;
                };
                Supplier<Integer> b = () -> { next.incrementAndGet(); return 23; };
                join = slice.forkStealing(PlanningBudget.Phase.SOLVE, List.of(a,b));
                return false;
            }
            public CompletableFuture<?> waitingFor() { return join; }
            public Integer result() { return join.join().stream().mapToInt(Integer::intValue).sum(); }
            public void close() {
                if (join == null || !join.isDone() || pool.used() != 32) throw new AssertionError("premature close");
                stage.release(32);
                closes.incrementAndGet();
            }
        };
        try (var scheduler = new PlanningScheduler(1, 1, 8, 10_000_000L)) {
            Throwable failure = null;
            Integer value = null;
            try { value = scheduler.submit(owner, sponsor).get(5, TimeUnit.SECONDS); }
            catch (CancellationException | ExecutionException ex) { failure = PlanRetention.cause(ex); }
            if (real ? !(failure instanceof AssertionError) || !"independent live failure".equals(failure.getMessage()) :
                control ? failure!=null || value==null || value!=40 || next.get()!=1 :
                    !(failure instanceof CancellationException) || next.get()!=0)
                throw new AssertionError("wrong stop", failure);
            if (first.get()!=1 || late.get()!=0 || closes.get()!=1 || scheduler.pendingRequests()!=0 ||
                    stage.reservedBytes()!=0 || pool.used()!=0) throw new AssertionError("wrong lifetime");
        } finally { stage.closeMemory(); }
    }
    public static void main(String[] args) throws Exception {
        for (var mode : args.length==0 ? new String[]{"ok","live","stage","stageFault","root","rootFault"} : args)
            test(mode);
    }
}
