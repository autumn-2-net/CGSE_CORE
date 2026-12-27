// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.util.*;
import java.math.BigInteger;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.cgse.core.CountAnytimeTest.*;

/** Pause real workers during physical validation and pricing. Poll from a third thread. */
public final class CountAnytimeParallelTest {
    static final class Barrier {
        final CountDownLatch verifying=new CountDownLatch(2), verified=new CountDownLatch(2);
        final CountDownLatch replay=new CountDownLatch(1), price=new CountDownLatch(1);
        volatile boolean active;
        void observe() {
            if (!active) return;
            for (var at:Thread.currentThread().getStackTrace()) {
                if (at.getClassName().equals(PlanVerification.class.getName()) &&
                        at.getMethodName().equals("verifyKeys") && replay.getCount()>0) {
                    verifying.countDown();
                    waitFor(replay);
                    return;
                }
                if (at.getClassName().equals(PlanPreference.class.getName()) &&
                        at.getMethodName().equals("of") && price.getCount()>0) {
                    verified.countDown();
                    waitFor(price);
                    return;
                }
            }
        }
        void waitFor(CountDownLatch gate) {
            try { if (!gate.await(8,TimeUnit.SECONDS)) throw new AssertionError("worker gate timeout"); }
            catch (InterruptedException e) { throw new AssertionError(e); }
        }
    }
    record Key(int id, Barrier barrier) {
        @Override public int hashCode() { barrier.observe(); return id; }
    }
    static void candidate(IntegerCountBranch<Key> branch, String id) {
        var counts=branch.model.recipes.stream().map(r -> r.id().equals(id) ? BigInteger.ONE :
                BigInteger.ZERO).toArray(BigInteger[]::new);
        branch.compiledCandidate(counts,new PlanStep.Batch(id,1));
    }
    @SuppressWarnings("unchecked")
    static void run(boolean next) throws Exception {
        var gate=new Barrier();
        var cancelled=new AtomicBoolean();
        var b=new PlanningBudget(0,1_000_000,1_000_000,0,64L<<20,cancelled::get,System::nanoTime,next);
        var t=new Key(0,gate);
        var rules=new ArrayList<GraphRecipe<Key>>();
        var stock=new LinkedHashMap<Key,Long>();
        for(int i=1;i<=17;i++){
            var raw=new Key(i,gate);
            stock.put(raw,1L);
            rules.add(new GraphRecipe<>("r"+i,"r"+i,List.of(new GraphRecipe.Slot<>(raw,1)),Map.of(t,1L)));
        }
        var s=new IntegerCountSearch<>(new GraphCompiler<>(rules),t,1,stock,Map.of(),Set.of(),Set.of(),
                false,true,b,0,null,false);
        var pending=(Deque<IntegerCountBranch<Key>>)field("pending").get(s);
        var one=pending.getFirst();
        var two=new IntegerCountBranch<>(one.model,one.execution,t,1,stock,Map.of(),Set.of(),false,true,b,0,List.of());
        candidate(one,"r1");
        candidate(two,"r2");
        pending.addLast(two);
        var parent = new PlanChannel<Key>(1);
        var order = new PlanChannel<Key>(1);
        s.forward(parent, PlanChannel.Scope.EXACT);
        parent.forward(order, PlanChannel.Scope.EXACT);
        parent.forward(order, PlanChannel.Scope.EXACT);
        var empty = order.latest();
        var running=new CountDownLatch(1);
        var job=new PlanningScheduler.Work<GraphPlan<Key>>() {
            public boolean advance(PlanningScheduler.Slice slice) { return s.step(slice); }
            public CompletableFuture<?> waitingFor() {
                var value=s.waitingFor();
                if (value!=null) running.countDown();
                return value;
            }
            public GraphPlan<Key> result(){ return s.result(); }
            public GraphPlan<Key> limited(PlanningBudget.Exhausted stop){ return s.result(); }
            public void close(){ s.close(); }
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
                var barrier=field("running").get(s);
                gate.replay.countDown();
                gate.waitFor(gate.verified);
                var committed = order.latest();
                var bytes = b.reservedBytes();
                var nodes = b.nodes();
                for(int i=0;i<256;i++){
                    check(order.latest() == committed && committed.plan() != null &&
                            committed.plan() == parent.latest().plan() && !committed.originalInfeasible(),
                            "missing early event");
                    var view=s.confirmedPlan();
                    if (i==0) early=view;
                    pure &= view==early && !s.confirmedInfeasible() && field("running").get(s)==barrier;
                }
                check(nodes == b.nodes() && bytes == b.reservedBytes() &&
                        early == committed.plan() && empty.plan() == null, "polling changed state " +
                        nodes + "/" + b.nodes() + " " + bytes + "/" + b.reservedBytes() +
                        " same=" + (early == committed.plan()));
                check(!result.isDone() && !s.waitingFor().isDone(),"workers escaped gate");
            } finally {
                gate.active=false;
                gate.replay.countDown();
                gate.price.countDown();
            }
            var last=result.get(8,TimeUnit.SECONDS);
            check(order.latest().plan() == last && order.latest().revision() > 0, "terminal disagreement");
            PlanVerifier.verify(last);
            PlanVerifier.verifyRuntimeInventory(last);
            System.out.println("next="+next+" visible="+(early!=null)+" pure="+pure+" final="+last.patternTimesExact());
            check(early!=null && pure,"missing or mutating snapshot during pricing");
            PlanVerifier.verify(early);
            PlanVerifier.verifyRuntimeInventory(early);
        } finally { s.close(); }
        check(b.reservedBytes()==0,"worker leak "+b.reservedBytes());
    }
    public static void main(String[] args) throws Exception {
        run(true);
        run(false);
    }
}
