// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicLong;

/** Cancellation follows all attached work, including overlap at handoff. */
public final class PlanningRequestOwnershipTest {
    public static void main(String[] args) {
        var time = new AtomicLong();
        var b = new PlanningBudget(0, 4096, 4096, () -> false, time::get);
        var order = new PlanningRequest<String, String>(b, time::get);
        var first = new CompletableFuture<String>();
        var second = new CompletableFuture<String>();
        var during = new CompletableFuture<String>();
        first.whenComplete((value, failure) -> order.attach(during));
        order.attach(first);
        order.attach(second);
        if (first.isDone() || second.isDone()) throw new AssertionError("premature worker stop");
        if (args.length == 0 || args[0].equals("cancel")) {
            order.cancel(false);
            if (!first.isCancelled() || !second.isCancelled() || !during.isCancelled() || !b.requestCancelled())
                throw new AssertionError("detached worker was left running");
        }
        var request = new PlanningRequest<String, String>(b, time::get);
        if (request.noticeDue(Long.MAX_VALUE)) throw new AssertionError("progress threshold overflow");
        if (!request.noticeDue(0)) throw new AssertionError("missing progress");
        if (request.noticeDue(0)) throw new AssertionError("repeated progress");
    }
}
