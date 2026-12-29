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
        Runnable hook;
        @Override public int hashCode() {
            if (hook != null) {
                var action = hook;
                hook = null;
                action.run();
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
    private void probe(String at) {
        if (point.equals(at) && !triggered) {
            triggered = true;
            fire();
        }
    }

    public long capacity(GraphRecipe<Item> recipe, long n) {
        probe("capacity");
        return !triggered && (point.equals("retry") || point.equals("power")) ? 0 : n;
    }
    public Object providerPool() {
        probe("pool");
        return point.equals("retry") ? this : null;
    }
    public boolean retryOnOutput() { probe("retry"); return true; }
    public double retryPower() { probe("power"); return 0; }

    public GraphJobRuntime.Outcome push(GraphRecipe<Item> recipe, long n, Map<Item, Long> inputs) {
        if (++pushes != 1 || n != 1 || !inputs.equals(Map.of(sample ? target : ore, 1L))) throw new AssertionError("repeated push");
        if (sync && job.accept(target, sample ? 2 : 1, false) != (sample ? 2 : 1)) throw new AssertionError("lost synchronous output");
        if (point.equals("push") || point.equals("sync")) fire();
        return GraphJobRuntime.Outcome.ACCEPTED;
    }
    public long deliver(Item key, long n) {
        if (++delivered != 1 || key != target || n != 1) throw new AssertionError("repeated delivery");
        if (point.equals("deliver")) fire();
        return n;
    }
    public long refund(Item key, long n) {
        if (++refunded != 1 || key != (sample ? target : ore) || n != 1) throw new AssertionError("repeated refund");
        if (point.equals("refund")) fire();
        return n;
    }

    private boolean armed, triggered;
    private boolean sample;

    public List<OutputObligations.ReturnChoice<Item>> returnChoices(GraphRecipe<Item> recipe, long runs) {
        probe("choices");
        if ((sample || point.equals("stamp")) && !armed) {
            armed = true;
            target.hook = () -> { triggered = true; fire(); };
        }
        return List.of();
    }

    private void test(String mode) {
        boolean jit = mode.endsWith("Jit");
        var parts = mode.replace("Jit","").split("_");
        point = parts[0];
        fault = parts[1];
        sync = !point.equals("push");
        sample = point.equals("sample");
        boolean provider = Set.of("capacity", "choices", "pool", "retry", "power").contains(point);
        boolean pre = sample || point.equals("stamp") || provider;
        var r = new GraphRecipe<>("make","make",List.of(new GraphRecipe.Slot<>(sample ? target : ore,1)),Map.of(target, sample ? 2L : 1L));
        var plan = new GraphPlan<>(target,1,sample,new PlanStep.Batch("make",1),Map.of("make",r),Map.of(sample ? target : ore, 1L),
                sample ? Map.of(target,1L) : Map.of(),Map.of(),GraphPlan.Result.FEASIBLE,0,0);
        PlanVerifier.verify(plan);
        PlanVerifier.verifyRuntimeInventory(plan);
        job = new GraphJobRuntime<>(plan,plan.initial(),Map.of(),Map.of(),
                jit ? GraphJobRuntime.Backend.JIT_GRAPH : GraphJobRuntime.Backend.GRAPH);
        // A funded self-loop enables feedback on the dependency scheduler.
        // Drain the old contents so one cyclic key can be stamped without hashing.
        // JIT has its own feedback and exercises the cyclic change notification.
        if (sample && !jit) job.drainChangedKeys();
        if (point.equals("refund")) job.cancel();
        Throwable seen = null;
        try {
            for (int t=0;t<3 && !job.finished();++t) job.tick(this,t,4);
        } catch (RuntimeException | Error stopped) { seen = PlanRetention.cause(stopped); }
        Throwable expected = switch(fault) { case "Cancel" -> cancelled; case "Nest", "Fatal" -> error; default -> null; };
        if (seen != expected || target.hook != null || triggered != pre) throw new AssertionError(mode+" wrong event",seen);
        if (fault.equals("Fault") && (point.equals("capacity") || point.equals("choices"))) {
            // A failed mandatory preflight needs operator attention. No host saw the input.
            var snapshot = job.snapshot();
            if (snapshot.state() != GraphJobRuntime.State.NEEDS_ATTENTION ||
                    !snapshot.owned().equals(plan.initial()) || !snapshot.expected().isEmpty() ||
                    !snapshot.uncertainInputs().isEmpty() || pushes + delivered + refunded != 0)
                throw new AssertionError("unconfirmed preflight changed inventory " + snapshot);
            var copy = new GraphJobRuntime<>(snapshot);
            if (copy.tick(this, 100, 4) != 0 || pushes != 0)
                throw new AssertionError("resuming an invalid grant");
            return;
        }
        if (pre) {
            if (fault.equals("Save") && (saved == null || !saved.owned().equals(plan.initial()) ||
                    !saved.uncertainInputs().isEmpty() || !saved.expected().isEmpty()))
                throw new AssertionError("incomplete save before push");
            if (seen != null && (pushes != 0 || !job.snapshot().owned().equals(plan.initial()) ||
                    !job.snapshot().uncertainInputs().isEmpty())) throw new AssertionError("unowned input");
            for (int t=3;t<16 && !job.finished();++t) job.tick(this,t,4);
            if (!job.finished() || refunded != (sample || fault.equals("Stop") ? 1 : 0) || pushes != (fault.equals("Stop") ? 0 : 1) || delivered != pushes)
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
    // A full machine refuses the next grant with the first physical batch
    // still outstanding. Recheck after the return, including a saved order.
    private static void inFlight(boolean reload, boolean hard) {
        var recipe = new GraphRecipe<>("r", "r", List.of(new GraphRecipe.Slot<>("ore", 1)), Map.of("part", 1L));
        var plan = new GraphPlan<>("part", 2, false, new PlanStep.Batch("r", 2), Map.of("r", recipe),
                Map.of("ore", 2L), Map.of(), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
        PlanVerifier.verify(plan);
        class Machine implements GraphJobRuntime.Adapter<String> {
            GraphJobRuntime<String> runtime = new GraphJobRuntime<>(plan, plan.initial(), Map.of(), Map.of(),
                    GraphJobRuntime.Backend.JIT_GRAPH);
            final Failure error = new Failure();
            final CancellationException stop = new CancellationException();
            boolean fired;
            int dispatched;
            long delivered;

            public long capacity(GraphRecipe<String> r, long n) { return dispatched == 0 || fired ? 1 : 0; }

            public boolean retryOnOutput() {
                if (fired) throw new AssertionError("repeated ticket refusal");
                fired = true;
                if (hard) throw new CompletionException(error);
                throw stop;
            }

            public GraphJobRuntime.Outcome push(GraphRecipe<String> r, long n, Map<String, Long> inputs) {
                if (++dispatched > 2 || n != 1 || !inputs.equals(Map.of("ore", 1L)))
                    throw new AssertionError("reissued paid input");
                if (dispatched == 2 && runtime.accept("part", 1, false) != 1) throw new AssertionError("second receipt");
                return GraphJobRuntime.Outcome.ACCEPTED;
            }

            public long deliver(String key, long n) { delivered += n; return n; }
            public long refund(String key, long n) { throw new AssertionError("unrequested refund"); }
        }
        var machine = new Machine();
        Throwable seen = null;
        try {
            for (int t = 0; t < 8 && !machine.fired; t++) machine.runtime.tick(machine, t, 8, () -> 0);
        } catch (RuntimeException | Error failure) { seen = PlanRetention.cause(failure); }
        var saved = machine.runtime.snapshot();
        if (!machine.fired || seen != (hard ? machine.error : machine.stop))
            throw new AssertionError("lost machine retry signal", seen);
        if (machine.dispatched != 1 || !saved.owned().equals(Map.of("ore", 1L)) ||
                !saved.expected().equals(Map.of("part", 1L)) || !saved.acceptedRuns().equals(Map.of("r", java.math.BigInteger.ONE)) ||
                !saved.uncertainInputs().isEmpty()) throw new AssertionError("changed outstanding receipt " + saved);
        if (reload) machine.runtime = new GraphJobRuntime<>(saved);
        if (machine.runtime.accept("part", 1, false) != 1) throw new AssertionError("first receipt missing");
        for (int t = 8; t < 24 && !machine.runtime.finished(); t++) machine.runtime.tick(machine, t, 8, () -> 0);
        if (machine.runtime.state() != GraphJobRuntime.State.COMPLETED ||
                machine.dispatched != 2 || machine.delivered != 2)
            throw new AssertionError("outstanding ticket duplicated or lost");
    }

    public static void main(String[] args) {
        if (args.length != 0) {
            for (String mode : args) new RuntimeReceiptTest().test(mode);
            return;
        }
        for (boolean reload : List.of(false, true))
            for (boolean hard : List.of(false, true)) inFlight(reload, hard);
        for (String point : List.of("capacity", "choices", "pool", "retry", "power")) {
            for (String variant : List.of("", "Jit")) {
                if (variant.isEmpty() && !point.equals("capacity") && !point.equals("choices")) continue;
                for (String fault : List.of("Save","Stop","Fault","Cancel","Nest","Fatal"))
                    new RuntimeReceiptTest().test(point+"_"+fault+variant);
            }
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
