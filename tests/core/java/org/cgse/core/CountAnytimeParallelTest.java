// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.util.*;
import java.util.concurrent.*;

import static org.cgse.core.CountAnytimeTest.*;

/** Pause real workers during physical validation and pricing. Poll from a third thread. */
public final class CountAnytimeParallelTest {
    static final class Barrier {
        final CountDownLatch verifying=new CountDownLatch(2), verified=new CountDownLatch(2);
        final CountDownLatch replay=new CountDownLatch(1), price=new CountDownLatch(1);
        final CountDownLatch firstPublished=new CountDownLatch(1);
        int delayed;
        volatile boolean active;
        PlanningBudget budget;
        List<IntegerCountBranch<Key>> branches;
        final ThreadLocal<Integer> checking = new ThreadLocal<>();

        void observe(int id) {
            if (!active || id == 0) return;
            var stage = budget.traceContext();
            if (stage != null && stage.stage() == PlanningCostTrace.Stage.VERIFY && replay.getCount() > 0) {
                checking.set(id);
                verifying.countDown();
                waitFor(replay);
                if (id == delayed) waitFor(firstPublished);
            }
            // Read only this worker's branch after its exact execution
            // count was computed, before scoring its initial debit.
            if (Objects.equals(checking.get(), id) && price.getCount() > 0 &&
                    branches.get(id - 1).witnessExecutions != null) {
                firstPublished.countDown();
                verified.countDown();
                waitFor(price);
            }
        }
        void waitFor(CountDownLatch gate) {
            try { if (!gate.await(8,TimeUnit.SECONDS)) throw new AssertionError("worker gate timeout"); }
            catch (InterruptedException e) { throw new AssertionError(e); }
        }
    }
    record Key(int id, Barrier barrier) {
        @Override public int hashCode() { barrier.observe(id); return id; }
    }
    static final class Wave<K> implements AutoCloseable {
        final IntegerCountSearch<K> owner;
        final List<IntegerCountBranch<K>> proposals = new ArrayList<>();
        boolean submitted;

        Wave(IntegerCountSearch<K> owner) { this.owner = owner; }

        boolean advance(PlanningScheduler.Slice slice) {
            if (submitted) return owner.step(slice);
            submitted = true;
            return owner.dispatchWave(proposals, slice);
        }

        public void close() {
            if (!submitted) proposals.forEach(IntegerCountBranch::close);
            owner.close();
        }
    }

    /** Both proposals use the original compiler coordinates and inventory.
     * Workers alone can validate and publish them. */
    static <K> Wave<K> competing(PlanningBudget b, java.util.function.IntFunction<K> keys,
                                  boolean fundSecond, boolean reverse) {
        K target = keys.apply(0);
        var rules = new ArrayList<GraphRecipe<K>>();
        var stock = new LinkedHashMap<K, Long>();
        for (int i = 1; i <= 2; i++) {
            var raw = keys.apply(i);
            if (i == 1 || fundSecond) stock.put(raw, 1L);
            rules.add(new GraphRecipe<>("r" + i, "r" + i, List.of(new GraphRecipe.Slot<>(raw, 1)), Map.of(target, 1L)));
        }
        var compiler = new GraphCompiler<>(rules);
        var wave = new Wave<>(new IntegerCountSearch<>(compiler, target, 1, stock, Map.of(), Set.of(),
                Set.of(), false, true, b, 0, null, false));
        try {
            wave.proposals.add(proposal(wave.owner, compiler, target, b, "r1"));
            wave.proposals.add(proposal(wave.owner, compiler, target, b, "r2"));
            if (reverse) Collections.reverse(wave.proposals);
            return wave;
        } catch (RuntimeException | Error failure) {
            wave.close();
            throw failure;
        }
    }

    public static void main(String[] args) throws Exception {
        // Allow either replay to be overtaken at a verifier checkpoint.
        for (int delayed = 0; delayed <= 2; delayed++) run(delayed);
    }

    private static void run(int delayed) throws Exception {
        var gate = new Barrier();
        gate.delayed = delayed;
        var b = new PlanningBudget(0, 1_000_000, 1_000_000, 0, 64L << 20, () -> false, System::nanoTime);
        b.enableMetrics();
        var wave = competing(b, i -> new Key(i, gate), true, false);
        var s = wave.owner;
        gate.budget = b;
        gate.branches = List.copyOf(wave.proposals);
        var parent = new PlanChannel<Key>(1);
        var order = new PlanChannel<Key>(1);
        s.forward(parent, PlanChannel.Scope.EXACT);
        parent.forward(order, PlanChannel.Scope.EXACT);
        parent.forward(order, PlanChannel.Scope.EXACT);
        var empty = order.latest();
        var running=new CountDownLatch(1);
        var job=new PlanningScheduler.Work<GraphPlan<Key>>() {
            public boolean advance(PlanningScheduler.Slice slice) { return wave.advance(slice); }
            public CompletableFuture<?> waitingFor() {
                var value=s.waitingFor();
                if (value!=null) running.countDown();
                return value;
            }
            public GraphPlan<Key> result(){ return s.result(); }
            public GraphPlan<Key> limited(PlanningBudget.Exhausted stop){ return s.result(); }
            public void close(){ wave.close(); }
        };
        try(var scheduler=new PlanningScheduler(2,1,4096,10_000_000)){
            gate.active=true;
            var result=scheduler.submit(job,b);
            GraphPlan<Key> early=null;
            boolean pure=true;
            try {
                gate.waitFor(running);
                gate.waitFor(gate.verifying);
                check(s.confirmedPlan()==null && !s.confirmedInfeasible(),
                        "pending verification promoted");
                check(order.latest() == empty && empty.revision() == 0, "unverified event");
                var barrier = s.waitingFor();
                gate.replay.countDown();
                gate.waitFor(gate.verified);
                var committed = order.latest();
                var bytes = b.reservedBytes();
                var nodes = b.nodes();
                for(int i=0;i<256;i++){
                    check(order.latest() == committed && committed.plan() != null &&
                            committed.plan() == parent.latest().plan() && !committed.status().originalInfeasible(),
                            "missing early event");
                    var view=s.confirmedPlan();
                    if (i==0) early=view;
                    pure &= view==early && !s.confirmedInfeasible() && s.awaitingWorkers() && !barrier.isDone();
                }
                check(nodes == b.nodes() && bytes == b.reservedBytes() &&
                        early == committed.plan() && empty.plan() == null, "polling changed state " +
                        nodes + "/" + b.nodes() + " " + bytes + "/" + b.reservedBytes() +
                        " same=" + (early == committed.plan()));
                check(!result.isDone() && !s.waitingFor().isDone(),"workers escaped gate");
            } finally {
                gate.active=false;
                gate.firstPublished.countDown();
                gate.replay.countDown();
                gate.price.countDown();
            }
            var last=result.get(8,TimeUnit.SECONDS);
            check(order.latest().plan() == last && order.latest().revision() > 0, "terminal disagreement");
            PlanVerifier.verify(last);
            PlanVerifier.verifyRuntimeInventory(last);
            System.out.println("visible="+(early!=null)+" pure="+pure+" final="+last.patternTimesExact());
            check(early!=null && pure,"missing or mutating snapshot during pricing");
            PlanVerifier.verify(early);
            PlanVerifier.verifyRuntimeInventory(early);
        } finally { wave.close(); }
        check(b.reservedBytes()==0,"worker leak "+b.reservedBytes());
    }
}
