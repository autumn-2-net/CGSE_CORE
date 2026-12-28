// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.List;
import java.util.Map;

/** A partially filled quote can cover the next activation, never the next payment. */
public final class JitFundedGrantTest {
    public static void main(String[] args) {
        paidPrefix();
        for (boolean fixed : List.of(false, true))
            for (boolean inline : List.of(false, true)) new Line(fixed, inline).run();
    }

    private static GraphPlan<String> plan(boolean fixed) {
        var rule = new GraphRecipe<>("roll", "machine", List.of(
                new GraphRecipe.Slot<>("raw", 2),
                new GraphRecipe.Slot<>("extra", 1, 1, fixed)), Map.of("out", 1L));
        var plan = new GraphPlan<>("out", 4, false, new PlanStep.Batch("roll", 4),
                Map.of("roll", rule), Map.of("raw", 8L, "extra", 4L),
                Map.of(), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
        PlanVerifier.verify(plan);
        PlanVerifier.verifyRuntimeInventory(plan);
        return plan;
    }

    private static void paidPrefix() {
        var plan = plan(false);
        var scheduler = new JitGraphScheduler<>(plan, plan.steps(), plan.patternTimesExact(), plan.initial()::get);
        scheduler.seedWindows(plan.initialExact(), Map.of("out", BigInteger.valueOf(4)), Map.of(), plan.initial()::get);
        check(scheduler.poll(0, plan.initial()::get, plan.initial()::get).runs() == 4, "planned lot");
        scheduler.accepted(2, key -> { throw new AssertionError("repeated funded scan"); }, key -> false, true);
        Map<String, Long> rest = Map.of("raw", 4L, "extra", 2L, "out", 2L);
        check(scheduler.poll(0, rest::get, rest::get).runs() == 2, "unpaid suffix");
    }

    private static final class Line implements GraphJobRuntime.Adapter<String> {
        final GraphJobRuntime<String> job;
        final boolean inline;
        int offered, paid, delivered;

        Line(boolean fixed, boolean inline) {
            this.inline = inline;
            job = new GraphJobRuntime<>(plan(fixed), Map.of("raw", 8L, "extra", 1L),
                    Map.of("extra", 3L), Map.of(), GraphJobRuntime.Backend.JIT_GRAPH);
        }

        void run() {
            for (int i = 0; i < 4; i++) {
                if (i != 0 && !inline) check(job.accept("extra", 1, false) == 1, "missing external receipt");
                check(job.tick(this, 2 * i, 1, () -> 0L) == 1, "funded payment");
                if (!inline) {
                    long before = job.checks();
                    check(job.tick(this, 2 * i + 1, 1, () -> 0L) == 0, "ran without all inputs");
                    check(job.checks() - before == 1 && offered == i + 1, "unfunded activation");
                    check(job.accept("out", 1, false) == 1, "missing delivery");
                }
            }
            job.tick(this, 8, 2, () -> 0L);
            check(job.finished() && paid == 4 && delivered == 4 && job.expected().isEmpty()
                    && job.owned().isEmpty(), "inventory divergence");
        }

        public long capacity(GraphRecipe<String> recipe, long requested) {
            offered++;
            return 1;
        }

        public GraphJobRuntime.Outcome push(GraphRecipe<String> recipe, long runs, Map<String, Long> inputs) {
            check(runs == 1 && inputs.equals(Map.of("raw", 2L, "extra", 1L)), "wrong debit");
            paid++;
            if (inline) {
                if (paid < 4) check(job.accept("extra", 1, false) == 1, "inline supply");
                check(job.accept("out", 1, false) == 1, "inline output");
            }
            return GraphJobRuntime.Outcome.ACCEPTED;
        }

        public long deliver(String key, long n) {
            check(key.equals("out"), "wrong output");
            delivered += n;
            return n;
        }
        public long refund(String key, long n) { throw new AssertionError("unexpected refund"); }
    }

    private static void check(boolean ok, String reason) {
        if (!ok) throw new AssertionError(reason);
    }
}
