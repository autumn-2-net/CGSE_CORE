// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/**
 * Both count suppliers have drained before the next coordinator slice.
 * The order deadline can expire before another call to integer.step.
 * A verified sibling or a fresh replay can survive an ordinary failure.
 * An unverified proposal must never reach the publication channel.
 */
public final class CountWorkerReceiptTest {
    static final class Failure extends RuntimeException {}
    static final class Fatal extends Error {}
    static final class Probe {
        final String mode;
        final AtomicBoolean fired = new AtomicBoolean();
        final AtomicBoolean retried = new AtomicBoolean();
        final PlanChannel<Key> order = new PlanChannel<>(1);
        volatile boolean expired;
        PlanningBudget budget;
        Probe(String mode) { this.mode = mode; }
        void fire() {
            if (mode.startsWith("plain") || mode.startsWith("deadline")) return;
            var context = budget.traceContext();
            if (context == null || context.stage() != PlanningCostTrace.Stage.VERIFY) return;
            if (!fired.compareAndSet(false, true)) {
                // The first throw aborts its supplier. A worker with spare
                // service can still take the original tree and replay r1.
                if (mode.startsWith("empty")) throw new Failure();
                if (mode.equals("recover") && retried.compareAndSet(false, true) && order.latest().revision() != 0)
                    throw new AssertionError("published before fresh verification");
                return;
            }
            if (mode.startsWith("cancel")) throw new CompletionException(new CancellationException("sibling"));
            if (mode.startsWith("fatal")) throw new CompletionException(new Fatal());
            throw new Failure();
        }
    }
    record Key(int id, Probe probe) {
        @Override public int hashCode() { if (id == 1) probe.fire(); return id; }
    }
    static void run(String mode) throws Exception {
        boolean late = !mode.startsWith("plain") && !mode.startsWith("fault");
        boolean recover = mode.equals("recover");
        var probe = new Probe(mode);
        var budget = new PlanningBudget(1, 1_000_000, 1_000_000, 0, 64L << 20,
                () -> false, () -> probe.expired ? 1_000_001L : 1L);
        budget.enableMetrics();
        probe.budget = budget;
        var wave = CountAnytimeParallelTest.competing(budget, i -> new Key(i, probe),
                !mode.startsWith("empty") && !recover, mode.startsWith("reverse"));
        var owner = wave.owner;
        var order = probe.order;
        owner.forward(order, PlanChannel.Scope.EXACT);
        var waiting = new AtomicBoolean();
        var limited = new AtomicBoolean();
        var job = new PlanningScheduler.Work<GraphPlan<Key>>() {
            boolean afterWave;
            public boolean advance(PlanningScheduler.Slice slice) {
                // A donated proposal can pause before verification. Inject at
                // the first drained wave with an actual receipt or worker fault,
                // before the coordinator gets to harvest that event.
                if (afterWave && late &&
                        (mode.startsWith("deadline") ? order.latest().plan() != null : probe.fired.get()))
                    probe.expired = true;
                afterWave = false;
                budget.checkpoint();
                return wave.advance(slice);
            }
            public CompletableFuture<?> waitingFor() {
                var next = owner.waitingFor();
                if (next != null) {
                    afterWave = true;
                    waiting.set(true);
                }
                return next;
            }
            public GraphPlan<Key> result() { return owner.result(); }
            public GraphPlan<Key> limited(PlanningBudget.Exhausted stop) {
                limited.set(true);
                return owner.confirmedPlan();
            }
            public void close() { wave.close(); }
        };
        GraphPlan<Key> result = null;
        Throwable stopped = null;
        // Only the work grant should limit transfers within this wave. The
        // injected order clock above controls the independent deadline.
        try (var scheduler = new PlanningScheduler(2,1,4096,Long.MAX_VALUE)) {
            try { result = scheduler.submit(job,budget).get(10,TimeUnit.SECONDS); }
            catch (ExecutionException | CancellationException stop) { stopped = PlanRetention.cause(stop); }
        }
        if (!waiting.get() || (!mode.startsWith("plain") && !mode.startsWith("deadline") && !probe.fired.get()))
            throw new AssertionError("did not reach worker check",stopped);
        if (budget.reservedBytes()!=0) throw new AssertionError("leak");
        if (mode.startsWith("cancel") || mode.startsWith("fatal") || mode.startsWith("empty")) {
            if (mode.startsWith("cancel") && stopped instanceof CancellationException ||
                    mode.startsWith("fatal") && stopped instanceof Fatal ||
                    mode.startsWith("empty") && stopped instanceof Failure && owner.result()==null &&
                            order.latest().revision()==0) return;
            throw new AssertionError("hard stop or mandatory failure lost",stopped);
        }
        if (late != limited.get() || order.latest().plan() != result ||
                result==null || !result.status().executable() || !result.missingExact().isEmpty() || stopped!=null ||
                probe.fired.get() && !result.patternTimesExact().equals(Map.of(recover ? "r1" : "r2",BigInteger.ONE)))
            throw new AssertionError("verified sibling not published",stopped);
        if (recover && (!probe.retried.get() || !result.target().equals(new Key(0,probe)) ||
                result.amount()!=1 || !result.initialExact().equals(Map.of(new Key(1,probe),BigInteger.ONE))))
            throw new AssertionError("missing fresh verification or wrong material balance");
        PlanVerifier.verify(result);
        PlanVerifier.verifyRuntimeInventory(result);
    }
    public static void main(String[] args) throws Exception {
        if (args.length==0) args="plain deadline fault late reverse cancel fatal empty recover".split(" ");
        for (var mode:args) run(mode);
    }
}
