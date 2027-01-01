// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** Full and explicitly cycle-free calls on the same public data; reread after cleanup. */
public final class RequestRoundTripTest {
    static final PlanningBudget.Exhausted LATE=new PlanningBudget.Exhausted(PlanningStatus.Stop.MEMORY_LIMIT,"late");
    static void test(String mode) throws Exception {
        boolean reduced=mode.contains("Less");
        var row=new GraphRecipe<>("make","make",List.of(new GraphRecipe.Slot<>("raw",1)),Map.of("part",1L));
        var compiler=new GraphCompiler<>(List.of(row));
        var input=new CapturedRecipe.Input<>(1,List.of(new CapturedRecipe.Candidate<>(new CapturedRecipe.Amount<>("raw",1),null,false)));
        var source=new CapturedRecipe<>(List.of(input),List.of(new CapturedRecipe.Amount<>("part",1)),false,false);
        var capture=new CapturedCatalog<>(List.of(new CapturedCatalog.Entry<>("make","make",source)));
        boolean captured=mode.contains("Capture");
        long available=reduced?3:7;
        var callbacks=new AtomicInteger();
        var b=new PlanningBudget(0,6_000_000,6_000_000,8192,128L<<20,()->false,System::nanoTime);
        var r=new RequestPlanningWork<>(captured?null:compiler,captured?capture:null,"part",7,
                Map.of("raw",available),Set.of(),null,true,reduced,reduced?"CRAFT_LESS":"REPORT_MISSING_ITEMS",
                CatalystPolicy.MINIMAL,true,false,b,()->false,report->callbacks.incrementAndGet());
        if(mode.contains("Acyclic")) r.graphMode(GraphMode.ACYCLIC);
        try {
            GraphPlan<String> first;
            if(mode.startsWith("queue")) try(var scheduler=new PlanningScheduler(1,2,8,2_000_000L)) {
                first=scheduler.submit(r,b).get(10,TimeUnit.SECONDS);
            } else if(mode.startsWith("fallback")) {
                first=r.limited(new PlanningBudget.Exhausted(PlanningStatus.Stop.SEARCH_LIMIT));
            } else {
                while(!r.advance(null)) {}
                first=r.result();
            }
            boolean restricted = mode.contains("Acyclic") || mode.startsWith("fallback");
            // Producing three is executable, but cannot certify delivery of seven.
            // A negative conclusion about a restricted domain stays local.
            var expected = new PlanningStatus(PlanningStatus.Run.FINISHED, PlanningStatus.Stop.COMPLETED,
                    reduced ? PlanningStatus.Plan.PARTIAL : PlanningStatus.Plan.FUNDED,
                    !reduced ? PlanningStatus.Proof.FEASIBLE :
                            restricted ? PlanningStatus.Proof.OPEN : PlanningStatus.Proof.INFEASIBLE,
                    restricted ? PlanningStatus.Model.RESTRICTED : PlanningStatus.Model.COMPLETE);
            if (!first.status().equals(expected) || !first.status().executable() || first.amount() != available ||
                    !first.initial().equals(Map.of("raw", available)) || reduced && r.reuseCandidate() != null)
                throw new AssertionError(mode + " bad accepted quantity " + first.status() + " " + first.amount());
            PlanVerifier.verify(first);
            var proof=first.seedOptimality();
            var reports=r.attempts();
            var account=r.activeBudget();
            long work=b.nodes(),active=account.nodes();
            int count=callbacks.get();
            if (count!=(mode.startsWith("fallback")?1:0)) throw new AssertionError("unexpected report count");
            for(int i=0;i<3;i++) {
                if(i!=0) r.close();
                if(!r.advance(null) || r.result()!=first || r.limited(LATE)!=first || r.result().seedOptimality()!=proof ||
                        work!=b.nodes() || active!=account.nodes() || count!=callbacks.get() || !reports.equals(r.attempts()))
                    throw new AssertionError("unsettled "+mode);
            }
        } finally {
            r.close();
            if(b.reservedBytes()!=0 || r.activeBudget().reservedBytes()!=0 || compiler.cacheMetrics().activeSearches()!=0)
                throw new AssertionError("unbalanced close");
        }
    }
    public static void main(String[] args) throws Exception {
        for(String mode:args.length==0?"direct directLess directCaptureAcyclicLess queueAcyclic queueAcyclicLess fallbackLess directAcyclic directAcyclicLess".split(" "):args) test(mode);
    }
}
