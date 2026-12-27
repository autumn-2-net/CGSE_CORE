// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.BiConsumer;

/** A dependency can complete inline before its observer finishes registering.
 * One worker makes the order deterministic. No private scheduler state is touched. */
public final class SchedulerInlineSignalFailureTest {
    private static Throwable root(Throwable x) {
        while ((x instanceof CompletionException || x instanceof ExecutionException) && x.getCause()!=null)
            x=x.getCause();
        return x;
    }
    private static void run(String mode) throws Exception {
        var account = new PlanningMemory(256);
        var b = new PlanningBudget(0, 10_000, () -> false).memory(account);
        var advances = new AtomicInteger();
        var closes = new AtomicInteger();
        var inline = new AtomicInteger();
        Throwable marker = mode.equals("control") ? null :
                mode.endsWith("Cancel") ? new CancellationException("registration") : new AssertionError("registration");
        var dependency = new CompletableFuture<Void>() {
            @Override public CompletableFuture<Void> whenComplete(BiConsumer<? super Void,? super Throwable> callback) {
                var child = super.whenComplete((value, error) -> {
                    inline.incrementAndGet();
                    callback.accept(value, error);
                });
                if (inline.get()!=1) throw new AssertionError("Expected inline wakeup");
                if (marker != null) {
                    if (mode.startsWith("wrapped")) throw new CompletionException(marker);
                    if (marker instanceof Error e) throw e;
                    throw (CancellationException)marker;
                }
                return child;
            }
        };
        dependency.complete(null);
        var work = new PlanningScheduler.Work<Integer>() {
            @Override public boolean advance(PlanningScheduler.Slice slice) {
                if (advances.incrementAndGet()==1) { b.reserve(64); return false; }
                return true;
            }
            @Override public CompletableFuture<?> waitingFor() { return dependency; }
            @Override public Integer result() { return 7; }
            @Override public void close() { closes.incrementAndGet(); b.release(64); }
        };
        try (var scheduler = new PlanningScheduler(1,1,8,100_000_000L)) {
            var future = scheduler.submit(work,b);
            Throwable error = null;
            int result = 0;
            try { result=future.get(5,TimeUnit.SECONDS); }
            catch (ExecutionException | CancellationException failure) { error=root(failure); }
            if (error!=marker || result!=(marker==null?7:0) || advances.get()!=(marker==null?2:1))
                throw new AssertionError("Inline wakeup defeated registration signal", error);
            if (inline.get()!=1 || closes.get()!=1 || scheduler.pendingRequests()!=0 || account.used()!=0)
                throw new AssertionError("Bad cleanup");
        }
    }
    public static void main(String[] argv) throws Exception {
        for (String mode : argv.length==0 ? new String[]{"control","directFatal","wrappedFatal","directCancel","wrappedCancel"} : argv)
            run(mode);
    }
}
