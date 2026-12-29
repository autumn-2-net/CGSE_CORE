// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;

/** A target paid from current stock must not be delivered twice after a key notification fault. */
public final class ReplanDeliveryTest implements GraphJobRuntime.Adapter<ReplanDeliveryTest.Material> {
    final class Material {
        boolean armed, fired;
        public int hashCode() {
            if (armed && !fired && job.remainingDelivery() == order - delivered) {
                // A partial delivery returns unaccepted items before the
                // host can observe the durable credit. Keep this single-shot
                // check disarmed during the reentrant inventory read.
                armed = false;
                if (job.held(goal) == order + 1 - delivered) {
                    fired = true;
                    throw new NotificationFailure();
                }
                armed = true;
            }
            return 12345;
        }
        public String toString() { return "P"; }
    }

    private static final class NotificationFailure extends RuntimeException {}

    private final Material goal = new Material();
    private long delivered, refunded, order;
    private GraphJobRuntime<Material> job;
    private final String mode;

    private ReplanDeliveryTest(String mode) {
        this.mode = mode.replace("Jit", "");
    }

    public long capacity(GraphRecipe<Material> r, long n) { throw new AssertionError("unexpected provider"); }
    public GraphJobRuntime.Outcome push(GraphRecipe<Material> r, long n, Map<Material, Long> in) {
        throw new AssertionError("unexpected work");
    }
    public long deliver(Material key, long n) {
        if (key != goal) throw new AssertionError("wrong material");
        long accepted = mode.equals("partial") && delivered == 0 ? 1 : n;
        delivered += accepted;
        goal.armed = !mode.equals("clean");
        return accepted;
    }
    public long refund(Material key, long n) {
        if (key != goal) throw new AssertionError("wrong surplus");
        refunded += n;
        return n;
    }

    private void run(String arg) {
        order = mode.equals("partial") ? 2 : 1;
        var original = new GraphPlan<>(goal, order, true, new PlanStep.Sequence(List.of()), Map.of(),
                Map.of(goal, order + 1), Map.of(goal, 1L), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
        PlanVerifier.verifyRuntimeInventory(original);
        job = new GraphJobRuntime<>(original, original.initial(), Map.of(), Map.of(),
                arg.endsWith("Jit") ? GraphJobRuntime.Backend.JIT_GRAPH : GraphJobRuntime.Backend.GRAPH);
        if (!mode.equals("direct")) {
            var cp = job.beginReplan();
            if (!job.replaceSuffix(cp.epoch(), original, Map.of(), Map.of())) throw new AssertionError("not installed");
        }
        for (int i = 0; i < 8 && !job.finished(); i++) {
            try {
                job.tick(this, i, 8);
            } catch (NotificationFailure failure) {
                if (!goal.fired || delivered == 0) throw failure;
            }
            if (i == 0 && mode.equals("reload")) job = new GraphJobRuntime<>(job.snapshot());
        }
        if (goal.fired == mode.equals("clean")) throw new AssertionError("inactive notification");
        if (!job.finished() || job.state() != GraphJobRuntime.State.COMPLETED || delivered != order
                || refunded != 1 || job.remainingDelivery() != 0 || job.held(goal) != 0)
            throw new AssertionError("duplicate target debit consumed the recovery seed");
    }

    public static void main(String[] args) {
        for (String mode : args.length == 0 ? new String[]{"clean", "direct", "replan", "partial", "reload",
                "cleanJit", "directJit", "replanJit", "partialJit", "reloadJit"} : args)
            new ReplanDeliveryTest(mode).run(mode);
    }
}
