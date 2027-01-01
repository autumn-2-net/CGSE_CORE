// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;
import java.util.concurrent.TimeUnit;

/** Public witness from an earlier directly emitted order cannot satisfy a later
 * forced manufacturing request. The second catalog supplies a real producer. */
public final class ExternalRootReuseTest {
    static final Map<String,Long> STOCK=Map.of("R",2L);
    static final Set<String> EMITTER=Set.of("T");
    static PlanningBudget budget() {
        return new PlanningBudget(0,1_000_000,1_000_000,8192,32L<<20,()->false,System::nanoTime);
    }
    static GraphCompiler<String> compiler(boolean factory) {
        if (!factory) return new GraphCompiler<>(List.of());
        return new GraphCompiler<>(List.of(new GraphRecipe<>("make","make",
                List.of(new GraphRecipe.Slot<>("R",1)),Map.of("T",1L))));
    }
    static void verify(GraphPlan<String> p,boolean force,String label) {
        if (!p.status().executable()) throw new AssertionError("no plan "+label);
        PlanVerifier.verify(p);
        var need=Map.of(force?"R":"T",2L);
        if (!p.initial().equals(need) || !p.patternTimes().equals(force?Map.of("make",2L):Map.of()))
            throw new AssertionError("wrong manufacturing boundary "+label+" expected inputs "+need);
    }
    static GraphPlan<String> graph(GraphCompiler<String> c, boolean force,Set<String> emission,GraphPlan<String> last) {
        var b=budget();
        var w=new GraphPlanningWork<>(c,"T",2,STOCK,emission,false,force,b);
        try {
            if (last!=null) w.reuseCandidate(last);
            while(!w.step()) {}
            return w.result();
        } finally {
            w.close();
            if (b.reservedBytes()!=0 || c.cacheMetrics().activeSearches()!=0) throw new AssertionError("leak");
        }
    }
    static RequestPlanningWork<String> request(GraphCompiler<String> c, PlanningBudget b) {
        return new RequestPlanningWork<>(c,"T",2,STOCK,EMITTER,null,false,false,"REPORT_MISSING_ITEMS",
                CatalystPolicy.MINIMAL,false,false,b,()->false,report->{});
    }
    static GraphPlan<String> run(RequestPlanningWork<String> w, PlanningBudget b) throws Exception {
        try (var scheduler=new PlanningScheduler(1,4,4096,2_000_000)) {
            return scheduler.submit(w,b).get(10,TimeUnit.SECONDS);
        }
    }
    public static void main(String[] args) throws Exception {
        for (String branch : args.length == 0 ? "graph request scope real externalOff allowDirect".split(" ") : args)
            run(branch);
    }

    private static void run(String branch) throws Exception {
        var c=compiler(true);
        if (branch.equals("request") || branch.equals("scope")) {
            var b=budget();
            var before=request(compiler(false),b);
            var direct=run(before,b);
            verify(direct,false,"direct-request");
            b=budget();
            verify(run(request(c,b),b),true,"cold-request");
            b=budget();
            var now=request(c,b);
            if (branch.equals("scope")) {
                var previous=before.reuseCandidate();
                if (previous==null) throw new AssertionError("scoped control missing");
                now.reuseCandidate(previous);
            } else now.reuseCandidate(direct);
            verify(run(now,b),true,branch);
            return;
        }
        var emitted=graph(compiler(false),false,EMITTER,null);
        verify(emitted,false,"direct-graph");
        var cold=graph(c,true,EMITTER,null);
        verify(cold,true,"cold-graph");
        switch(branch) {
            case "graph" -> verify(graph(c,true,EMITTER,emitted),true,branch);
            case "real" -> verify(graph(c,true,EMITTER,cold),true,branch);
            case "externalOff" -> verify(graph(c,true,Set.of(),emitted),true,branch);
            case "allowDirect" -> verify(graph(c,false,EMITTER,emitted),false,branch);
            default -> throw new IllegalArgumentException(branch);
        }
    }
}
