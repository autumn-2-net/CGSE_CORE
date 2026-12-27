// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** A CPU destruction handoff cannot finalize custody inside an unresolved storage callback. */
public final class GraphCancellationHandoffTest implements GraphJobRuntime.Adapter<String> {
    private final GraphJobRuntime<String> job;
    private final long grant;
    private boolean nested;
    private long returned, detached;

    GraphCancellationHandoffTest(GraphJobRuntime.Backend backend, long grant) {
        var recipe = new GraphRecipe<>("make", "make", List.of(new GraphRecipe.Slot<>("R", 1L)), Map.of("P", 1L));
        var plan = new GraphPlan<>("P", 2L, false, new PlanStep.Batch("make", 2L), Map.of("make", recipe),
                Map.of("R", 2L), Map.of(), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
        this.job = new GraphJobRuntime<>(plan, plan.initial(), Map.of(), Map.of(), backend);
        this.grant = grant;
    }

    public long capacity(GraphRecipe<String> r, long requested) { throw new AssertionError("capacity"); }
    public GraphJobRuntime.Outcome push(GraphRecipe<String> r, long n, Map<String, Long> inputs) { throw new AssertionError("push"); }
    public long deliver(String key, long n) { throw new AssertionError("deliver"); }
    public long refund(String key, long n) {
        if (nested || !key.equals("R") || n != 2) throw new AssertionError("unexpected second transfer");
        nested = true;
        try {
            detached += job.detachCancelledInventory().getOrDefault("R", 0L);
        } catch (IllegalStateException busy) {
            // Refusing an in-progress transfer is safe. The owner retries once the callback returns.
        }
        returned += grant;
        return grant;
    }

    private void run() {
        job.cancel();
        job.tick(this, 0, 1, () -> 0L);
        if (job.state() == GraphJobRuntime.State.CANCELLING)
            detached += job.detachCancelledInventory().getOrDefault("R", 0L);
        if (!nested || job.state() != GraphJobRuntime.State.CANCELLED || !job.owned().isEmpty() || returned + detached != 2) {
            throw new AssertionError(job.state() + " returned=" + returned + " detached=" + detached + " held=" + job.owned());
        }
        if (!job.detachCancelledInventory().isEmpty()) throw new AssertionError("duplicate detachment");
    }

    public static void main(String[] args) {
        var failures = new ArrayList<String>();
        for (var backend : GraphJobRuntime.Backend.values()) for (long n = 0; n <= 2; n++) {
            String id = backend + "/accept=" + n;
            try {
                new GraphCancellationHandoffTest(backend, n).run();
                System.out.println("PASS " + id);
            } catch (RuntimeException | AssertionError failure) {
                System.out.println("FAIL " + id + " " + failure);
                failures.add(id + " " + failure);
            }
        }
        if (!failures.isEmpty()) throw new AssertionError(failures);
    }
}
