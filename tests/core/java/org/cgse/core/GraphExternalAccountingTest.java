// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class GraphExternalAccountingTest implements GraphJobRuntime.Adapter<String> {
    private GraphJobRuntime<String> job;
    private int pushes;
    private long delivered;

    public long capacity(GraphRecipe<String> recipe, long requested) { return requested; }
    public GraphJobRuntime.Outcome push(GraphRecipe<String> recipe, long runs, Map<String, Long> inputs) {
        pushes++;
        check(inputs.equals(Map.of("R", 1L)), "inputs");
        check(job.accept("P", 1, false) == 1, "physical receipt");
        return GraphJobRuntime.Outcome.ACCEPTED;
    }
    public long deliver(String key, long n) { delivered += n; return n; }
    public long refund(String key, long n) { throw new AssertionError("unexpected refund"); }

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    private void finish(GraphJobRuntime.Backend backend, boolean restore, boolean zero) {
        var recipe = new GraphRecipe<>("make", "make", List.of(new GraphRecipe.Slot<>("R", 1L, 0)), Map.of("P", 1L));
        var plan = new GraphPlan<>("P", 1L, false, new PlanStep.Batch("make", 1L), Map.of("make", recipe),
                Map.of("R", 1L), Map.of(), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
        job = new GraphJobRuntime<>(plan, plan.initial(), Map.of(), Map.of(), backend);
        long epoch = job.beginReplan().epoch();
        check(job.replaceSuffix(epoch, plan, Map.of(), zero ? Map.of("spare", 0L) : Map.of()), "install");
        if (restore) job = new GraphJobRuntime<>(job.snapshot());
        for (int t = 0; t < 16 && !job.finished(); t++) job.tick(this, t, 8, () -> 0L);
        check(pushes == 1 && job.state() == GraphJobRuntime.State.COMPLETED && delivered == 1
                        && job.owned().isEmpty() && job.expected().isEmpty() && job.receivableKeys().isEmpty(),
                "state=" + job.state() + " pushed=" + pushes + " delivered=" + delivered
                        + " owned=" + job.owned() + " expected=" + job.expected() + " receivable=" + job.receivableKeys());
    }

    private static void overflow(boolean invalid) {
        var owners = new OutputObligations<>(Map.of("B", Long.MAX_VALUE));
        var before = owners.snapshot();
        Map<String, Long> additional = new LinkedHashMap<>();
        additional.put("A", 1L);
        additional.put("B", invalid ? -1L : 1L);
        try {
            owners.addExternal(additional);
            throw new AssertionError("invalid addition accepted");
        } catch (IllegalArgumentException | ArithmeticException | IllegalStateException expected) {
            check(owners.snapshot().equals(before), "partial external addition " + owners.external());
        }
    }

    private static void overReturn() {
        var owners = new OutputObligations<>(Map.of("A", 1L));
        owners.dispatch("make", 1L, Map.of("A", 2L), false);
        var before = owners.snapshot();
        try {
            owners.returned("A", 4L);
            throw new AssertionError("over-return accepted");
        } catch (IllegalStateException | IllegalArgumentException expected) {
            check(owners.snapshot().equals(before), "over-return drained valid owners " + owners.snapshot());
        }
    }

    private static void test(List<String> failures, String id, Runnable action) {
        try {
            action.run();
            System.out.println("PASS " + id);
        } catch (RuntimeException | AssertionError failure) {
            System.out.println("FAIL " + id + " " + failure);
            failures.add(id + " " + failure);
        }
    }
    public static void main(String[] args) {
        var failures = new ArrayList<String>();
        for (var backend : GraphJobRuntime.Backend.values()) for (var restore : List.of(false, true)) for (var zero : List.of(false, true)) {
            test(failures, backend + "/reload=" + restore + "/zero=" + zero,
                    () -> new GraphExternalAccountingTest().finish(backend, restore, zero));
        }
        test(failures, "overflow", () -> overflow(false));
        test(failures, "negative", () -> overflow(true));
        test(failures, "overReturn", GraphExternalAccountingTest::overReturn);
        test(failures, "two windows", () -> {
            var owners = new OutputObligations<>(Map.of("A", Long.MAX_VALUE));
            owners.dispatch("make", 1L, Map.of("A", 2L), false);
            owners.returned("A", Long.MAX_VALUE);
            check(owners.external().isEmpty() && owners.inFlight("A") == 2, "over-retired physical flight");
            owners.returned("A", 2L);
            check(owners.all().isEmpty(), "stranded receipt");
        });
        if (!failures.isEmpty()) throw new AssertionError(failures);
    }
}
