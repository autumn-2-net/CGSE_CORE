// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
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

    @SuppressWarnings("unchecked")
    static void split(IntegerCountSearch<String> owner) throws Exception {
        var pending = IntegerCountSearch.class.getDeclaredField("pending");
        pending.setAccessible(true);
        var q = (Deque<IntegerCountBranch<String>>)pending.get(owner);
        var split = IntegerCountBranch.class.getDeclaredMethod("splitPoint",ExactRational[].class,int.class);
        split.setAccessible(true);
        // Use a real complementary split, without assigning any branch state.
        split.invoke(q.getFirst(),new ExactRational[]{new ExactRational(BigInteger.ONE,BigInteger.TWO)},0);
        if (owner.step() || q.size()!=2) throw new AssertionError("No two-worker wave");
    }

    static void run(String mode) throws Exception {
        boolean count = mode.startsWith("count");
        int length = count ? 18 : 520;
        String target = "m"+length;
        List<GraphRecipe<String>> recipes = new ArrayList<>();
        for (int i=0; i<length; i++) recipes.add(new GraphRecipe<>("r"+i,"r"+i,
                List.of(new GraphRecipe.Slot<>("m"+i,1)),Map.of("m"+(i+1),1L)));
        var compiler = new GraphCompiler<>(recipes);
        var gate = new Gate();
        var b = new PlanningBudget(0,2_000_000,2_000_000,0,128L << 20,gate,System::nanoTime,true);
        var counts = !count ? null : new IntegerCountSearch<>(compiler,target,1,Map.of("m0",1L),
                Map.of(),Set.of(),Set.of(),false,true,b,System.nanoTime(),null,false);
        if (counts!=null) split(counts);
        var graph = count ? null : compiler.begin(target,Map.of(),Set.of(),b);
        var closes = new AtomicInteger();
        var work = new PlanningScheduler.Work<Boolean>() {
            boolean checked;
            @Override public CompletableFuture<?> waitingFor() {
                return count ? counts.waitingFor() : graph.waitingFor();
            }
            @Override public boolean advance(PlanningScheduler.Slice slice) {
                if (!checked) gate.coordinator = Thread.currentThread();
                try {
                    while (true) {
                        if (count ? counts.step(slice) : graph.step(slice)) return true;
                        var signal = waitingFor();
                        if (signal == null) continue;
                        if (!checked) {
                            await(gate.entered);
                            if (signal.isDone()) throw new AssertionError("Barrier completed before worker release");
                            if (mode.endsWith("Cancel")) signal.cancel(false);
                            if (mode.endsWith("Complete")) signal.complete(null);
                            var owner = waitingFor();
                            if (owner==null || owner.isDone()) throw new AssertionError("Observer settled the live owner: "+mode);
                            checked = true;
                        }
                        return false;
                    }
                } finally { gate.open(); }
            }
            @Override public Boolean result() {
                if (!checked) throw new AssertionError("No live fork observed");
                if (!count) return graph.result()!=null;
                var plan = counts.result();
                if (plan==null || !plan.feasible() || counts.infeasible()) return false;
                PlanVerifier.verify(plan);
                return plan.patternTimesExact().size()==length;
            }
            @Override public void close() {
                if (count) counts.close(); else graph.close();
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
                "countCancel countComplete countNormal").split(" ");
        for (String mode : args) run(mode);
    }
}
