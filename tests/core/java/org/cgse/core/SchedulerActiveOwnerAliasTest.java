// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/**
 * Public API misuse boundary. A caller accidentally reissues an active owner.
 * Rejecting the duplicate must not close the earlier submitter's Work or memory.
 * This test does NOT request support for sharing budgets or workers.
 */
public final class SchedulerActiveOwnerAliasTest {
    private static final class Active implements PlanningScheduler.Work<Integer> {
        final PlanningBudget budget;
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch resume = new CountDownLatch(1);
        final AtomicInteger closes = new AtomicInteger();
        Active(PlanningBudget b) { budget=b; }
        @Override public boolean advance(PlanningScheduler.Slice slice) {
            budget.reserve(64);
            entered.countDown();
            try {
                if (!resume.await(5, TimeUnit.SECONDS)) throw new AssertionError("resume");
            } catch (InterruptedException e) {
                throw new AssertionError(e);
            }
            budget.reserve(1);
            budget.release(1);
            return true;
        }
        @Override public Integer result() { return 7; }
        @Override public void close() {
            if (closes.getAndIncrement()==0) budget.release(64);
        }
    }
    private static class Other implements PlanningScheduler.Work<Integer> {
        @Override public boolean advance(PlanningScheduler.Slice slice) { throw new AssertionError("admitted"); }
        @Override public Integer result() { return -1; }
    }
    private static PlanningBudget budget(PlanningMemory m) {
        return new PlanningBudget(0, 128, () -> false).memory(m);
    }
    private static void test(String mode) throws Exception {
        var pool = new PlanningMemory(256);
        var b = budget(pool);
        var owner = new Active(b);
        boolean aliasWork = mode.equals("both") || mode.equals("work");
        boolean aliasBudget = mode.equals("both") || mode.equals("budget");
        var other = aliasBudget ? b : budget(pool);
        try (var scheduler = new PlanningScheduler(1,1,8,100_000_000)) {
            var accepted = scheduler.submit(owner,b);
            long held;
            int closed;
            try {
                if (!owner.entered.await(5,TimeUnit.SECONDS)) throw new AssertionError("not admitted");
                try {
                    PlanningScheduler.Work<Integer> second = aliasWork ? owner : new Other();
                    scheduler.submit(second,other).get(5,TimeUnit.SECONDS);
                    throw new AssertionError("duplicate succeeded");
                } catch (ExecutionException e) {
                    if (!(e.getCause() instanceof PlanningBudget.Exhausted ||
                          e.getCause() instanceof IllegalArgumentException ||
                          e.getCause() instanceof IllegalStateException ||
                          e.getCause() instanceof RejectedExecutionException)) throw e;
                } catch (IllegalArgumentException | IllegalStateException | RejectedExecutionException expected) {
                    if (!aliasWork && !aliasBudget) throw expected;
                }
                held = pool.used();
                closed = owner.closes.get();
            } finally {
                owner.resume.countDown();
            }
            if (accepted.get(5,TimeUnit.SECONDS)!=7 || held!=64 || closed!=0 || owner.closes.get()!=1 || pool.used()!=0)
                throw new AssertionError("duplicate prematurely retired the active owner");
        }
    }
    public static void main(String[] args) throws Exception {
        for (String m : args.length == 0 ? new String[]{"control","work","budget","both"} : args) test(m);
    }
}
