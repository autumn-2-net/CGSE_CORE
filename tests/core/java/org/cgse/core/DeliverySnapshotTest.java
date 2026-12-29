// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;

/** Stable hash values and no exceptions. Save on a material change after transfer returned. */
public final class DeliverySnapshotTest implements GraphJobRuntime.Adapter<DeliverySnapshotTest.Item> {
    final class Item {
        Runnable save;
        public int hashCode() {
            if (save != null && job.remainingDelivery() == order - delivered) {
                // Skip the transient interval before a partial refund
                // is back in owned inventory. held() also hashes the key.
                var action = save;
                save = null;
                if (job.held(key) == order + 1 - delivered) action.run();
                else save = action;
            }
            return 63;
        }
        public String toString() { return "T"; }
    }
    private GraphJobRuntime<Item> job;
    private GraphJobRuntime.Snapshot<Item> save;
    private final Item key = new Item();
    private long delivered, refunded, order;
    private boolean observe;

    public long capacity(GraphRecipe<Item> r, long n) { throw new AssertionError(); }
    public GraphJobRuntime.Outcome push(GraphRecipe<Item> r, long n, Map<Item, Long> inputs) { throw new AssertionError(); }
    public long deliver(Item target, long n) {
        long accepted = 1;
        if (target != key || n <= 0) throw new AssertionError();
        delivered += accepted;
        if (observe && save == null) key.save = () -> save = job.snapshot();
        return accepted;
    }
    public long refund(Item target, long n) { refunded += n; return n; }

    private void run(String arg) {
        observe = !arg.startsWith("control");
        order = arg.startsWith("full") ? 1 : 2;
        var plan = new GraphPlan<>(key, order, true, new PlanStep.Sequence(List.of()), Map.of(),
                Map.of(key, order + 1), Map.of(key, 1L), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
        PlanVerifier.verifyRuntimeInventory(plan);
        job = new GraphJobRuntime<>(plan, plan.initial(), Map.of(), Map.of(),
                arg.endsWith("Jit") ? GraphJobRuntime.Backend.JIT_GRAPH : GraphJobRuntime.Backend.GRAPH);
        var cp = job.beginReplan();
        if (!job.replaceSuffix(cp.epoch(), plan, Map.of(), Map.of())) throw new AssertionError("install failed");
        job.tick(this, 0, 8);
        if (observe != (save != null)) throw new AssertionError("snapshot hook");
        if (save == null) save = job.snapshot();
        if (save.remainingDelivery() != order - delivered)
            throw new AssertionError("durable order still owes an accepted delivery");
        // Continue from the observed save. The live run may already
        // have refunded the seed after that point.
        refunded = 0;
        job = new GraphJobRuntime<>(save);
        for (int tick = 1; tick < 8 && !job.finished(); tick++) job.tick(this, tick, 8);
        if (delivered != order || refunded != 1 || !job.finished()) throw new AssertionError("wrong restored totals");
    }
    public static void main(String[] args) {
        for (String mode : args.length == 0 ? new String[]{"control", "full", "partial",
                "controlJit", "fullJit", "partialJit"} : args) new DeliverySnapshotTest().run(mode);
    }
}
