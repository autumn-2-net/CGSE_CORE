// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

/** Queue refusal is a terminal public outcome, including after scheduler cleanup. */
public final class RequestQueueReceiptTest {
    static PlanningBudget.Exhausted refuse(RequestPlanningWork<String> r, PlanningBudget b) throws Exception {
        try (var scheduler=new PlanningScheduler(1,1,32,1_000_000L)) {
            var gate=new CompletableFuture<Void>();
            var first=scheduler.submit(new PlanningScheduler.Work<Boolean>() {
                public boolean advance(PlanningScheduler.Slice ignored) {return gate.isDone();}
                public CompletableFuture<?> waitingFor(){return gate;}
                public Boolean result(){return true;}
            },new PlanningBudget(0,100,()->false));
            try {
                scheduler.submit(r,b).get(5,TimeUnit.SECONDS);
                throw new AssertionError("queue did not reject second order");
            } catch (ExecutionException failed) {
                if(failed.getCause() instanceof PlanningBudget.Exhausted refusal &&
                        refusal.limit()==PlanningBudget.Limit.QUEUE_LIMIT) return refusal;
                throw failed;
            } finally {
                gate.complete(null);
                first.get(5,TimeUnit.SECONDS);
            }
        }
    }
    static void test(String mode) throws Exception {
        var make=new GraphRecipe<>("a","a",List.of(new GraphRecipe.Slot<>("raw",1)),Map.of("part",1L));
        var compiler=new GraphCompiler<>(List.of(make));
        var b=new PlanningBudget(0,1_000_000,1_000_000,8192,64L<<20,()->false,System::nanoTime,true);
        var callbacks=new AtomicInteger();
        var r=new RequestPlanningWork<>(compiler,"part",1,Map.of("raw",1L),Set.of(),null,
                false,false,"DEFAULT",CatalystPolicy.MINIMAL,!mode.contains("Single"),false,
                b,()->false,report->callbacks.incrementAndGet());
        try {
            PlanningBudget.Exhausted original;
            if(mode.startsWith("direct")) {
                original=new PlanningBudget.Exhausted(PlanningBudget.Limit.QUEUE_LIMIT);
                try {r.limited(original);throw new AssertionError("manual rejection reopened");}
                catch(PlanningBudget.Exhausted failed){if(failed!=original)throw failed;}
                r.close();
            } else original=refuse(r,b);
            var reports=r.attempts();
            long before=b.nodes();
            if(mode.endsWith("Cancel"))b.cancel();
            RuntimeException outcome=null;
            try {
                if(mode.contains("Advance")) r.advance(null);
                else r.limited(new PlanningBudget.Exhausted(PlanningBudget.Limit.MEMORY_LIMIT, "late diagnostic"));
            } catch(RuntimeException failed){outcome=failed;}
            if(mode.endsWith("Cancel")) {
                if(!(outcome instanceof CancellationException))throw new AssertionError("lost real cancellation",outcome);
            } else if(outcome!=original)throw new AssertionError("queue admission was reopened or relabelled",outcome);
            if(!reports.equals(r.attempts()) || before!=b.nodes() || r.result()!=null || r.reuseCandidate()!=null ||
                    callbacks.get()!=0 || r.activeBudget()!=b || r.fallbackMode())throw new AssertionError("changed after refusal");
        } finally {
            r.close();
            if(b.reservedBytes()!=0 || r.activeBudget().reservedBytes()!=0 || compiler.cacheMetrics().activeSearches()!=0)
                throw new AssertionError("leak");
        }
    }
    public static void main(String[] args)throws Exception {
        for(String mode:args.length==0?"direct directAdvance queueCancel queue queueSingle queueAdvance".split(" "):args)test(mode);
    }
}
