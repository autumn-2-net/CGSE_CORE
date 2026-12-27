// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.List;
import java.util.Map;

/** A one-time priming recipe and a recurring split both return the carrier. */
public final class JitRetiredSourceTest implements GraphJobRuntime.Adapter<String> {
    private int slots, pushed;
    private long delivered, returned;
    private GraphJobRuntime<String> job;

    public static void main(String[] args) {
        for (boolean reload : List.of(false, true))
            for (String first : List.of("out", "side", "single"))
                for (boolean overlap : List.of(false, true))
                    new JitRetiredSourceTest().exercise(first, reload, overlap);
    }

    private void exercise(String first, boolean reload, boolean overlap) {
        boolean splitOutputs = !first.equals("single");
        String primer = splitOutputs ? "side" : "out";
        String last = first.equals("out") ? "side" : "out";
        var prime = new GraphRecipe<>("prime", "prime", List.of(new GraphRecipe.Slot<>("base", 1)),
                Map.of("raw", 4L, primer, 1L));
        var split = new GraphRecipe<>("split", "split", List.of(new GraphRecipe.Slot<>("raw", 1)),
                splitOutputs ? Map.of("out", 1L, "side", 1L) : Map.of("out", 1L));
        var word = new PlanStep.Sequence(List.of(new PlanStep.Batch("prime", 1), new PlanStep.Batch("split", 4)));
        var stock = Map.of("base", 1L);
        var plan = new GraphPlan<>("out", splitOutputs ? 4 : 5, false, word, Map.of("prime", prime, "split", split),
                stock, Map.of(), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
        PlanVerifier.verify(plan);
        job = new GraphJobRuntime<>(plan, stock, Map.of(), Map.of(), GraphJobRuntime.Backend.JIT_GRAPH);
        check(tick(0, 1) == 1, "prime");
        if (!overlap) receive(primer, 1);
        receive("raw", 4);
        if (reload) job = new GraphJobRuntime<>(job.snapshot());
        check(tick(1, 2) == 2 && job.held("raw") == 2, "two lanes");
        if (overlap) receive(primer, 1);
        if (splitOutputs) receive(first, 1);
        check(job.accept(last, 1, true) == 1 && tick(2, 1) == 0, "partial or simulated wake");
        receive(last, 1);
        if (overlap) {
            check(tick(3, 1) == 0 && job.jitRetryMetrics().early() == 0, "competing owner");
            check(tick(6, 1) == 1, "timer");
        } else {
            check(tick(3, 1) == 1 && job.jitRetryMetrics().early() == 1, "retired producer blocked " + last);
        }
        receive(last, 1);
        if (splitOutputs) receive(first, 1);
        check(tick(overlap ? 7 : 4, 1) == 1, "second grant");
        if (splitOutputs) receive("side", 2);
        receive("out", 2);
        check(tick(8, 0) == 0 && job.finished() && job.owned().isEmpty() && job.expected().isEmpty() &&
                pushed == 5 && delivered == (splitOutputs ? 4 : 5) && returned == (splitOutputs ? 5 : 0), "unbalanced settlement");
    }

    private int tick(int time, int capacity) {
        slots = capacity;
        return job.tick(this, time, 16, () -> 0L);
    }

    private void receive(String key, long n) {
        check(job.accept(key, n, false) == n, "receipt");
    }

    public long capacity(GraphRecipe<String> recipe, long requested) { return slots == 0 ? 0 : 1; }
    public boolean retryOnOutput() { return true; }
    public GraphJobRuntime.Outcome push(GraphRecipe<String> recipe, long runs, Map<String, Long> inputs) {
        check(--slots >= 0 && runs == 1 && inputs.equals(recipe.inputs()), "capacity or stock");
        pushed++;
        return GraphJobRuntime.Outcome.ACCEPTED;
    }
    public long deliver(String key, long n) { check(key.equals("out"), "output"); delivered += n; return n; }
    public long refund(String key, long n) { check(key.equals("side"), "refund"); returned += n; return n; }

    private static void check(boolean ok, String reason) {
        if (!ok) throw new AssertionError(reason);
    }
}
