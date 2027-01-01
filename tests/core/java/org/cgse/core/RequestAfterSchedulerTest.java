// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongSupplier;

/** Let the scheduler own both the failure and the close before rereading it. */
public final class RequestAfterSchedulerTest {
    private static final class Clock implements LongSupplier {
        PlanningBudget budget;
        boolean fired;
        public long getAsLong() {
            if (!fired && budget!=null && budget.diagnostics().contains("order_proven_infeasible;")) fired=true;
            return fired ? 2_000_001L : 1L;
        }
    }
    static RuntimeException stop(RequestPlanningWork<String> r,boolean advance) {
        try {
            if (advance) r.advance(null);
            else r.limited(new PlanningBudget.Exhausted(PlanningStatus.Stop.MEMORY_LIMIT, "late"));
        } catch (RuntimeException failure) { return failure; }
        throw new AssertionError("reopened a failed order");
    }
    static void barrier(PlanningScheduler scheduler) throws Exception {
        // Subsequent work on the only worker. No race with future.whenComplete.
        scheduler.submit(new PlanningScheduler.Work<Boolean>() {
            public boolean advance(PlanningScheduler.Slice s) {return true;}
            public Boolean result(){return Boolean.TRUE;}
        },new PlanningBudget(0,100,()->false)).get(5,TimeUnit.SECONDS);
    }
    static void test(String mode) throws Exception {
        var raw=new GraphRecipe<>("make","make",List.of(new GraphRecipe.Slot<>("raw",1)),Map.of("part",1L));
        var compiler=new GraphCompiler<>(List.of(raw));
        var clock=new Clock();
        var cancelled=new AtomicBoolean();
        boolean proof=mode.contains("proof"),fallback=mode.contains("fallback");
        long n=proof?1_000_000:1;
        var b=new PlanningBudget(proof?1:0,n,n,0,64L<<20,cancelled::get,clock);
        if(proof)clock.budget=b;
        var r=new RequestPlanningWork<>(compiler,"part",1,Map.<String,Long>of(),Set.of(),null,true,
                false,"DEFAULT",CatalystPolicy.MINIMAL,fallback,false,b,cancelled::get,report->{});
        Throwable original;
        if(mode.startsWith("direct")) {
            try {
                while(!r.advance(null)) {}
                throw new AssertionError("did not hit terminal limit");
            } catch(RuntimeException failed){original=failed;}
            finally{r.close();}
        } else try(var scheduler=new PlanningScheduler(1,4,1,10_000_000L)) {
            try {
                var got=scheduler.submit(r,b).get(10,TimeUnit.SECONDS);
                throw new AssertionError("did not hit terminal limit "+got.status());
            } catch(ExecutionException ex){original=ex.getCause();}
            barrier(scheduler);
        }
        var reports=r.attempts();
        var selected=r.result();
        long work=b.nodes();
        var outcome=PlanningFailure.status(original);
        if (outcome==null || reports.primary()==null || reports.primary().status().originalInfeasible()!=proof ||
                proof && (outcome.proof() != PlanningStatus.Proof.INFEASIBLE || !clock.fired) ||
                !proof && outcome.stop() != PlanningStatus.Stop.SEARCH_LIMIT && outcome.stop() != PlanningStatus.Stop.GRAPH_LIMIT ||
                (reports.fallback()!=null)!=fallback)
            throw new AssertionError("bad first outcome "+mode+" "+outcome+" "+reports+" "+b.diagnostics(),original);
        if(mode.endsWith("Cancel")) b.cancel();
        if(mode.endsWith("Host")) cancelled.set(true);
        var late=stop(r,mode.contains("Advance"));
        if(!reports.equals(r.attempts()) || work!=b.nodes() || b.reservedBytes()!=0 ||
                compiler.cacheMetrics().activeSearches()!=0 || selected!=r.result())
            throw new AssertionError("ownership or outcome changed");
        if(mode.endsWith("Cancel") || mode.endsWith("Host")) {
            if(!(late instanceof CancellationException)) throw new AssertionError("explicit cancel not honored",late);
        } else if(!outcome.equals(PlanningFailure.status(late)) || late!=original)
            throw new AssertionError("scheduler disposal overwrote the original terminal outcome",late);
    }
    public static void main(String[] args) throws Exception {
        for(String test:args.length==0?"direct directproof basic basicAdvance fallback proof proofAdvance basicCancel proofHost".split(" "):args) test(test);
    }
}
