// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.List;
import java.util.Map;

import org.cgse.core.GraphJobRuntime.Backend;
import org.cgse.core.GraphJobRuntime.Outcome;
import org.cgse.core.GraphJobRuntime.State;

/** Dispatch credits can be exhausted for several owner ticks after the last push. */
public final class ZeroCreditSettlementTest implements GraphJobRuntime.Adapter<String> {
    private final GraphJobRuntime<String> job;
    private int probes, pushes;
    private long delivered, refunded, room = Long.MAX_VALUE;

    private ZeroCreditSettlementTest(Backend backend, int runs) {
        var input = Map.of("raw", (long) runs);
        var recipe = new GraphRecipe<>("mix", "machine", List.of(new GraphRecipe.Slot<>("raw", 1)),
                Map.of("item", 2L, "side", 1L));
        var plan = new GraphPlan<>("item", 2L * runs, false, new PlanStep.Batch("mix", runs),
                Map.of("mix", recipe), input, Map.of(), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
        job = new GraphJobRuntime<>(plan, input, Map.of(), Map.of(), backend);
    }

    public static void main(String[] args) {
        for (var backend : Backend.values()) {
            new ZeroCreditSettlementTest(backend, 1).waitForEveryReceipt();
            new ZeroCreditSettlementTest(backend, 1).reloadAndReject();
            new ZeroCreditSettlementTest(backend, 2).pending();
            new ZeroCreditSettlementTest(backend, 1).cancel();
        }
        System.out.println("ZeroCreditSettlementTest PASS");
    }

    private void waitForEveryReceipt() {
        check(job.tick(this, 0, 1) == 1);
        check(job.accept("item", 2, false) == 2);
        check(job.tick(this, 1, 0) == 0 && job.state() == State.RUNNING && delivered == 0);
        check(job.accept("side", 1, false) == 1);
        job.suspend(true);
        check(job.tick(this, 2, 0) == 0 && delivered == 0 && refunded == 0);
        job.suspend(false);
        check(job.tick(this, 3, 0) == 0 && job.state() == State.COMPLETED);
        check(probes == 1 && pushes == 1 && delivered == 2 && refunded == 1 && job.owned().isEmpty());
    }

    private void reloadAndReject() {
        check(job.tick(this, 0, 1) == 1);
        var restored = new GraphJobRuntime<>(job.snapshot());
        check(restored.accept("item", 2, false) == 2 && restored.accept("side", 1, false) == 1);
        room = 1;
        check(restored.tick(this, 1, 0) == 0 && restored.state() == State.SETTLING);
        check(delivered == 1 && refunded == 0 && restored.remainingDelivery() == 1);
        var again = new GraphJobRuntime<>(restored.snapshot());
        check(again.tick(this, 2, 1) == 0 && again.state() == State.COMPLETED);
        check(delivered == 2 && refunded == 1 && probes == 1 && pushes == 1 && again.owned().isEmpty());
    }

    private void pending() {
        check(job.tick(this, 0, 1) == 1);
        check(job.accept("item", 2, false) == 2 && job.accept("side", 1, false) == 1);
        check(job.tick(this, 1, 0) == 0 && job.state() == State.RUNNING);
        check(probes == 1 && pushes == 1 && delivered == 0 && refunded == 0);
        check(job.tick(this, 4, 1) == 1 && probes == 2 && pushes == 2);
        check(job.accept("item", 2, false) == 2 && job.accept("side", 1, false) == 1);
        check(job.tick(this, 5, 0) == 0 && job.state() == State.COMPLETED);
        check(delivered == 4 && refunded == 2 && job.owned().isEmpty());
    }

    private void cancel() {
        check(job.tick(this, 0, 1) == 1);
        check(job.accept("item", 2, false) == 2 && job.accept("side", 1, false) == 1);
        job.cancel();
        check(job.tick(this, 1, 0) == 0 && delivered == 0 && refunded == 0);
        check(job.tick(this, 2, 2) == 0 && job.state() == State.CANCELLED);
        check(delivered == 0 && refunded == 3);
    }

    public long capacity(GraphRecipe<String> recipe, long requested) { probes++; return 1; }
    public Outcome push(GraphRecipe<String> recipe, long runs, Map<String, Long> inputs) {
        check(runs == 1 && inputs.equals(Map.of("raw", 1L)));
        pushes++;
        return Outcome.ACCEPTED;
    }
    public long deliver(String key, long amount) {
        check(key.equals("item"));
        delivered += Math.min(amount, room);
        return Math.min(amount, room);
    }
    public long refund(String key, long amount) { refunded += amount; return amount; }
    private static void check(boolean condition) { if (!condition) throw new AssertionError(); }
}
