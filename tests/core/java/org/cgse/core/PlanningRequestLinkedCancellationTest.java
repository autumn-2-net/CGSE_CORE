// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** A stage bridge forwards the JDK-supplied exception, with no custom exception wrapping. */
public final class PlanningRequestLinkedCancellationTest {
    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    private static void run(String mode) throws Exception {
        var memory = new PlanningMemory(128);
        var budget = new PlanningBudget(0, 1_000, () -> false).memory(memory);
        var request = new PlanningRequest<String, String>(budget);
        var provider = new CompletableFuture<Void>();
        var closes = new AtomicInteger();
        try (var scheduler = new PlanningScheduler(1, 2, 8, 10_000_000)) {
            var parked = scheduler.submit(new PlanningScheduler.Work<String>() {
                public boolean advance(PlanningScheduler.Slice slice) {
                    budget.reserve(32);
                    return false;
                }
                public CompletableFuture<?> waitingFor() { return provider; }
                public String result() { throw new AssertionError("still parked"); }
                public void close() { closes.incrementAndGet(); budget.release(32); }
            }, budget);
            request.attach(parked);
            scheduler.submit(new PlanningScheduler.Work<Integer>() {
                public boolean advance(PlanningScheduler.Slice slice) { return true; }
                public Integer result() { return 1; }
            }, new PlanningBudget(0, 100, () -> false)).get(5, TimeUnit.SECONDS);
            check(memory.used() == 32 && scheduler.pendingRequests() == 1, "park failed");

            var upstream = new CompletableFuture<String>();
            var stage = switch (mode) {
                case "direct" -> upstream;
                case "chain" -> upstream.thenApply(value -> value);
                case "copy" -> upstream.copy();
                default -> throw new IllegalArgumentException(mode);
            };
            request.attach(stage);
            stage.whenComplete((value, error) -> {
                if (error == null) request.complete(value);
                else request.completeExceptionally(error);
            });
            check(upstream.cancel(false) && request.isCompletedExceptionally(), "cancellation lost at bridge");
            var late = new CompletableFuture<Void>();
            request.attach(late);
            System.out.println(mode + " parkedCancelled=" + parked.isCancelled() + " lateCancelled=" + late.isCancelled()
                    + " requestCancelled=" + budget.requestCancelled() + " pending=" + scheduler.pendingRequests()
                    + " held=" + memory.used() + " closed=" + closes);
            check(parked.isCancelled() && late.isCancelled() && budget.requestCancelled()
                    && scheduler.pendingRequests() == 0 && memory.used() == 0 && closes.get() == 1,
                    "wrapped cancellation stranded a sibling");
        }
    }

    private static void ordinaryFailure() {
        var budget = new PlanningBudget(0, 1_000, () -> false);
        var request = new PlanningRequest<String, String>(budget);
        var worker = new CompletableFuture<Void>();
        request.attach(worker);
        request.completeExceptionally(new java.util.concurrent.CompletionException(new IllegalStateException()));
        check(!budget.requestCancelled() && !worker.isDone(), "ordinary failure cancelled a sibling");
    }

    public static void main(String[] args) throws Exception {
        ordinaryFailure();
        for (var mode : args.length == 0 ? new String[]{"direct", "chain", "copy"} : args) run(mode);
    }
}
