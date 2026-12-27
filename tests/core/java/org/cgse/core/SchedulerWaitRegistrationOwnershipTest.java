// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.BiConsumer;

/** The active worker still owns the dependency registration callback.
 * Neither cancellation, queue abandonment nor an inline wake may retire it mid-call.
 * The sentinel uses the same FIFO executor to establish the concurrent order. */
public final class SchedulerWaitRegistrationOwnershipTest {
    private static void await(CountDownLatch gate) {
        boolean interrupted=false;
        try {
            while (true) {
                try {
                    if (!gate.await(5,TimeUnit.SECONDS)) throw new AssertionError("barrier timeout");
                    return;
                } catch (InterruptedException expected) { interrupted=true; }
            }
        } finally { if (interrupted) Thread.currentThread().interrupt(); }
    }
    static void run(String mode) throws Exception {
        boolean parallel=mode.equals("parallel");
        boolean inline=parallel || mode.startsWith("inline");
        boolean shutdown=mode.endsWith("Shutdown");
        boolean cancel=!parallel && !mode.equals("control");
        var pool = new PlanningMemory(256);
        var b = new PlanningBudget(0,10_000,()->false).memory(pool);
        var entered = new CountDownLatch(1); var resume = new CountDownLatch(1);
        var released = new CountDownLatch(1);
        var inCallback = new AtomicBoolean();
        var early = new AtomicBoolean();
        var advances = new AtomicInteger(); var closes = new AtomicInteger();
        var dependency = new CompletableFuture<Void>() {
            @Override public CompletableFuture<Void> whenComplete(BiConsumer<? super Void,? super Throwable> action) {
                inCallback.set(true);
                try {
                    var ret = super.whenComplete(action);
                    entered.countDown();
                    await(resume);
                    return ret;
                } finally { inCallback.set(false); }
            }
        };
        if (inline) dependency.complete(null);
        var work = new PlanningScheduler.Work<Integer>() {
            @Override public boolean advance(PlanningScheduler.Slice slice) {
                if (advances.incrementAndGet()==1) { b.reserve(64); return false; }
                if (inCallback.get()) early.set(true);
                return true;
            }
            @Override public CompletableFuture<?> waitingFor() { return dependency; }
            @Override public Integer result() { return 7; }
            @Override public void close() {
                if (inCallback.get()) early.set(true);
                closes.incrementAndGet();
                b.release(64);
                released.countDown();
            }
        };
        var scheduler=new PlanningScheduler(parallel?2:1,2,8,100_000_000L);
        try {
            var accepted=scheduler.submit(work,b);
            long during;
            try {
                await(entered);
                if (parallel) {
                    var other=new PlanningScheduler.Work<Integer>() {
                        @Override public boolean advance(PlanningScheduler.Slice slice) { return true; }
                        @Override public Integer result() { return 3; }
                    };
                    scheduler.submit(other,new PlanningBudget(0,100,()->false)).get(5,TimeUnit.SECONDS);
                } else if (shutdown) scheduler.close();
                else if (cancel && !accepted.cancel(false)) throw new AssertionError("failed to cancel");
                during=pool.used();
            } finally { resume.countDown(); }
            dependency.complete(null);
            if (cancel && !accepted.isCancelled()) throw new AssertionError("lost cancellation");
            if (!cancel && accepted.get(5,TimeUnit.SECONDS)!=7) throw new AssertionError("lost reply");
            await(released);
            if (during!=64 || early.get() || advances.get()!=(cancel?1:2) || closes.get()!=1 || pool.used()!=0)
                throw new AssertionError("wait callback ownership escaped during registration");
        } finally { resume.countDown(); scheduler.close(); }
    }
    public static void main(String[] args) throws Exception {
        for (String mode : args.length==0 ? new String[]{"control","parkCancel","parkShutdown","inlineCancel",
                "inlineShutdown","parallel"} : args) run(mode);
    }
}
