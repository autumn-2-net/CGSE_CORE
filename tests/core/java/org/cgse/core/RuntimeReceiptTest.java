// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;
import java.util.concurrent.*;

/** A signal before a handoff cannot turn a held item into an ambiguous
 * debit. A signal from the receiver cannot turn the debit into free stock. */
public final class RuntimeReceiptTest implements GraphJobRuntime.Adapter<RuntimeReceiptTest.Item> {
    static final class Failure extends Error {}
    static final class Item {
        String frame;
        Runnable hook;
        @Override public int hashCode() {
            if (hook != null) for (var at : Thread.currentThread().getStackTrace()) {
                boolean hit = frame.equals("stamp") ?
                        at.getClassName().equals(GraphJobRuntime.class.getName()) && at.getMethodName().equals("markChanged") :
                        at.getClassName().equals(AdaptiveScheduling.class.getName()) &&
                                (at.getMethodName().equals("begin") || at.getMethodName().equals("sample"));
                if (!hit) continue;
                var action = hook;
                hook = null;
                action.run();
                break;
            }
            return 3;
        }
    }

    private final Item ore = new Item(), target = new Item();
    private final Failure error = new Failure();
    private final CancellationException cancelled = new CancellationException("stop");
    private GraphJobRuntime<Item> job;
    private GraphJobRuntime.Snapshot<Item> saved;
    private String point, fault;
    private int pushes, delivered, refunded;
    private boolean sync;
    private void fire() {
        switch (fault) {
            case "Save" -> saved = job.snapshot();
            case "Stop" -> job.cancel();
            case "Cancel" -> throw cancelled;
            case "Nest" -> throw new CompletionException(error);
            case "Fatal" -> throw error;
            case "Fault" -> throw new IllegalStateException("unavailable");
            default -> throw new AssertionError(fault);
        }
    }
    public long capacity(GraphRecipe<Item> recipe, long n) { return n; }
    public GraphJobRuntime.Outcome push(GraphRecipe<Item> recipe, long n, Map<Item, Long> inputs) {
        if (++pushes != 1 || n != 1 || !inputs.equals(Map.of(ore,1L))) throw new AssertionError("repeated push");
        if (sync && job.accept(target, 1, false) != 1) throw new AssertionError("lost synchronous output");
        if (point.equals("push") || point.equals("sync")) fire();
        return GraphJobRuntime.Outcome.ACCEPTED;
    }
    public long deliver(Item key, long n) {
        if (++delivered != 1 || key != target || n != 1) throw new AssertionError("repeated delivery");
        if (point.equals("deliver")) fire();
        return n;
    }
    public long refund(Item key, long n) {
        if (++refunded != 1 || key != ore || n != 1) throw new AssertionError("repeated refund");
        if (point.equals("refund")) fire();
        return n;
    }

    @SuppressWarnings("unchecked")
    private void test(String mode) throws Exception {
        boolean jit = mode.endsWith("Jit");
        var parts = mode.replace("Jit","").split("_");
        point = parts[0];
        fault = parts[1];
        sync = !point.equals("push");
        boolean pre = point.equals("sample") || point.equals("stamp");
        var r = new GraphRecipe<>("make","make",List.of(new GraphRecipe.Slot<>(ore,1)),Map.of(target,1L));
        var plan = new GraphPlan<>(target,1,false,new PlanStep.Batch("make",1),Map.of("make",r),Map.of(ore,1L),
                Map.of(),Map.of(),GraphPlan.Result.FEASIBLE,0,0);
        job = new GraphJobRuntime<>(plan,plan.initial(),Map.of(),Map.of(),
                jit ? GraphJobRuntime.Backend.JIT_GRAPH : GraphJobRuntime.Backend.GRAPH);
        if (point.equals("refund")) job.cancel();
        if (pre) {
            var field = GraphJobRuntime.class.getDeclaredField("adaptive");
            field.setAccessible(true);
            ((AdaptiveScheduling<Item>)field.get(job)).watch("make", Set.of(target));
            target.frame = point;
            target.hook = this::fire;
        }
        Throwable seen = null;
        try {
            for (int t=0;t<3 && !job.finished();++t) job.tick(this,t,4);
        } catch (RuntimeException | Error stopped) { seen = PlanRetention.cause(stopped); }
        Throwable expected = switch(fault) { case "Cancel" -> cancelled; case "Nest", "Fatal" -> error; default -> null; };
        if (seen != expected || target.hook != null) throw new AssertionError(mode+" wrong event",seen);
        if (pre) {
            if (fault.equals("Save") && (saved == null || !saved.owned().equals(plan.initial()) ||
                    !saved.uncertainInputs().isEmpty() || !saved.expected().isEmpty()))
                throw new AssertionError("incomplete save before push");
            if (seen != null && (pushes != 0 || !job.snapshot().owned().equals(plan.initial()) ||
                    !job.snapshot().uncertainInputs().isEmpty())) throw new AssertionError("unowned input");
            for (int t=3;t<16 && !job.finished();++t) job.tick(this,t,4);
            if (!job.finished() || refunded != (fault.equals("Stop") ? 1 : 0) || pushes + refunded != 1 || delivered != pushes)
                throw new AssertionError(mode + " lost pending dispatch: " + job.snapshot());
        } else {
            var snap = job.snapshot();
            boolean delivery = point.equals("deliver");
            if (job.state() != GraphJobRuntime.State.NEEDS_ATTENTION ||
                    snap.state() != GraphJobRuntime.State.NEEDS_ATTENTION ||
                    !snap.uncertainInputs().equals(Map.of(delivery?target:ore,1L)) ||
                    !snap.owned().equals(point.equals("sync") ? Map.of(target,1L) : Map.of()) ||
                    !snap.expected().equals(point.equals("push") ? Map.of(target,1L) : Map.of()) ||
                    pushes != (point.equals("refund") ? 0 : 1) || delivered != (delivery ? 1 : 0) ||
                    refunded != (point.equals("refund") ? 1 : 0))
                throw new AssertionError(mode+" missing handoff evidence "+snap);
            var copy = new GraphJobRuntime<>(snap);
            if (copy.tick(this,100,8)!=0 || copy.state()!=GraphJobRuntime.State.NEEDS_ATTENTION)
                throw new AssertionError("retried ambiguous transfer");
        }
    }
    public static void main(String[] args) throws Exception {
        if (args.length != 0) {
            for (String mode : args) new RuntimeReceiptTest().test(mode);
            return;
        }
        for (String variant : List.of("", "Jit")) {
            for (String point : List.of("sample","stamp","push","sync","deliver","refund")) {
                var faults = point.equals("sample") || point.equals("stamp") ?
                        List.of("Save","Stop","Fault","Cancel","Nest","Fatal") : List.of("Fault","Cancel","Nest","Fatal");
                for (String fault : faults) new RuntimeReceiptTest().test(point+"_"+fault+variant);
            }
        }
    }
}
