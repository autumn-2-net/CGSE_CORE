// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

/** A public readiness observation must not be able to settle a worker barrier. */
public final class SchedulerWaitHandleTest {
    static final class Gate implements BooleanSupplier {
        final CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        volatile Thread coordinator;
        @Override public boolean getAsBoolean() {
            Thread owner = coordinator;
            if (owner != null && owner != Thread.currentThread()) {
                entered.countDown();
                await(release);
            }
            return false;
        }
        void open() { coordinator = null; release.countDown(); }
    }

    static void await(CountDownLatch event) {
        try {
            if (!event.await(5,TimeUnit.SECONDS)) throw new AssertionError("Worker gate not reached");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError(interrupted);
        }
    }

    static void run(String mode) throws Exception {
        boolean count = mode.startsWith("count");
        boolean request = mode.startsWith("request");
        int length = count ? 18 : 520;
        String target = "m"+length;
        List<GraphRecipe<String>> recipes = new ArrayList<>();
        for (int i=0; i<length; i++) recipes.add(new GraphRecipe<>("r"+i,"r"+i,
                List.of(new GraphRecipe.Slot<>("m"+i,1)),Map.of("m"+(i+1),1L)));
        var compiler = new GraphCompiler<>(recipes);
        var gate = new Gate();
        var b = new PlanningBudget(0,2_000_000,2_000_000,0,128L << 20,gate,System::nanoTime);
        var counts = !count ? null : new IntegerCountSearch<>(compiler,target,1,Map.of("m0",1L),
                Map.of(),Set.of(),Set.of(),false,true,b,System.nanoTime(),null,false);
        if (count) {
            CountTreeDrainTest.prepare(counts, 1);
            if (counts.step()) throw new AssertionError("Expected a retained split");
        }
        var graph = count || request ? null : compiler.begin(target,Map.of(),Set.of(),b);
        var main = !request ? null : new GraphPlanningWork<>(compiler,target,1,Map.of("m0",1L),false,true,b);
        var closes = new AtomicInteger();
        var work = new PlanningScheduler.Work<Boolean>() {
            CompletableFuture<?> observed;
            @Override public CompletableFuture<?> waitingFor() {
                return request ? main.waitingFor() : count ? counts.waitingFor() : graph.waitingFor();
            }
            @Override public boolean advance(PlanningScheduler.Slice slice) {
                if (observed == null) gate.coordinator = Thread.currentThread();
                else if (!observed.isDone()) throw new AssertionError("Resumed before barrier completed");
                boolean done = request ? main.advance(slice) : count ? counts.step(slice) : graph.step(slice);
                var signal = waitingFor();
                if (!done && observed == null && signal != null) {
                    try {
                        await(gate.entered);
                        if (signal.isDone()) throw new AssertionError("Barrier completed before worker release");
                        if (mode.endsWith("Cancel")) signal.cancel(false);
                        if (mode.endsWith("Complete")) signal.complete(null);
                        observed = waitingFor();
                        if (observed==null || observed.isDone()) throw new AssertionError("Observer settled the live owner: "+mode);
                    } finally { gate.open(); }
                }
                gate.coordinator = null;
                return done;
            }
            @Override public Boolean result() {
                if (observed == null || !observed.isDone()) throw new AssertionError("No completed owner barrier");
                if (!count && !request) return graph.result()!=null;
                var plan = request ? main.result() : counts.result();
                if (plan==null || !plan.feasible() || count && counts.infeasible()) return false;
                PlanVerifier.verify(plan);
                return plan.patternTimesExact().size()==length;
            }
            @Override public void close() {
                if (request) main.close(); else if (count) counts.close(); else graph.close();
                closes.incrementAndGet();
            }
        };
        try (var scheduler = new PlanningScheduler(2,1,64,10_000_000L)) {
            boolean ok = scheduler.submit(work,b).get(10,TimeUnit.SECONDS);
            System.out.println(mode+" result="+ok+" closes="+closes.get()+" reserved="+b.reservedBytes());
            if (!ok || closes.get()!=1 || scheduler.pendingRequests()!=0 || b.reservedBytes()!=0)
                throw new AssertionError("Wrong result or release count");
        } finally { gate.open(); }
    }

    public static void main(String[] args) throws Exception {
        if (args.length==0) args = ("compileCancel compileComplete compileNormal " +
                "countCancel countComplete countNormal requestCancel requestComplete requestNormal").split(" ");
        for (String mode : args) run(mode);
    }
}
