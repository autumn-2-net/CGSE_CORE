// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;

/** Reading an order or failing a key notification before dispatch must never
 * expose a debit which is neither owned nor attached to a provider handoff. */
public final class DispatchStampTest implements GraphJobRuntime.Adapter<DispatchStampTest.Item> {
    static final class Item {
        Runnable inspect;
        @Override public int hashCode() {
            if (inspect != null) for (var at : Thread.currentThread().getStackTrace()) {
                if (at.getClassName().equals(GraphJobRuntime.class.getName()) && at.getMethodName().equals("markChanged")) {
                    var callback = inspect;
                    inspect = null;
                    callback.run();
                    break;
                }
            }
            return 11;
        }
    }

    private final Item raw = new Item(), target = new Item();
    private GraphJobRuntime<Item> job;
    private GraphJobRuntime.Snapshot<Item> before;
    private long delivered, sent, refunded;

    public long capacity(GraphRecipe<Item> recipe, long requested) { return requested; }
    public GraphJobRuntime.Outcome push(GraphRecipe<Item> recipe, long runs, Map<Item, Long> inputs) {
        if (sent++ != 0 || runs != 1 || !inputs.equals(Map.of(raw, 1L))) throw new AssertionError("debit");
        if (job.accept(target, 1, false) != 1) throw new AssertionError("return");
        return GraphJobRuntime.Outcome.ACCEPTED;
    }
    public long deliver(Item key, long amount) {
        if (key != target || amount != 1 || delivered++ != 0) throw new AssertionError("delivery");
        return amount;
    }
    public long refund(Item key, long amount) {
        if (key != raw || amount != 1 || refunded++ != 0) throw new AssertionError("refund");
        return amount;
    }

    private void run(String mode) {
        var r = new GraphRecipe<>("r", "r", List.of(new GraphRecipe.Slot<>(raw, 1)), Map.of(target, 1L));
        var plan = new GraphPlan<>(target, 1, false, new PlanStep.Batch("r", 1), Map.of("r", r),
                Map.of(raw, 1L), Map.of(), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
        PlanVerifier.verifyRuntimeInventory(plan);
        job = new GraphJobRuntime<>(plan, plan.initial(), Map.of(), Map.of(),
                mode.endsWith("Jit") ? GraphJobRuntime.Backend.JIT_GRAPH : GraphJobRuntime.Backend.GRAPH);
        boolean stop = mode.startsWith("stop");
        target.inspect = () -> {
            if (stop) job.cancel();
            else if (mode.startsWith("throw")) throw new IllegalStateException("host notification unavailable");
            else before = job.snapshot();
        };
        job.tick(this, 1, 1);
        if (target.inspect != null) throw new AssertionError("probe inactive");
        if (mode.startsWith("save")) {
            if (before == null || !before.owned().equals(plan.initial()) || !before.acceptedRuns().isEmpty() ||
                    !before.uncertainInputs().isEmpty() || !before.expected().isEmpty())
                throw new AssertionError("temporary unowned material " + before);
        }
        var dirty = job.drainChangedKeys();
        if (!dirty.contains(raw) || !dirty.contains(target) || !job.drainChangedKeys().isEmpty())
            throw new AssertionError("lost change");
        for (int tick = 2; tick < 8 && !job.finished(); ++tick) job.tick(this, tick, 8);
        if (!job.finished() || sent != (stop ? 0 : 1) || delivered != sent || refunded + sent != 1)
            throw new AssertionError("sent=" + sent + " delivered=" + delivered + " refunded=" + refunded);
    }
    public static void main(String[] args) {
        for (var mode : args.length == 0 ? "save saveJit throw throwJit stop stopJit".split(" ") : args)
            new DispatchStampTest().run(mode);
    }
}
