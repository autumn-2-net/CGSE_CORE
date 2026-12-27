// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;
import java.math.BigInteger;

/** For a closed return pool, repaying a verified startup debt is real even
 * though the token has a producer. The cycle annotation can be late. */
public final class PoolStartupReceiptTest {
    static Object get(Object owner,String f) throws Exception {
        var field=owner.getClass().getDeclaredField(f);
        field.setAccessible(true);
        return field.get(owner);
    }
    static GraphRecipe<String> rule(String id,String key,Map<String,Long> yields) {
        return new GraphRecipe<>(id,id,List.of(new GraphRecipe.Slot<>(key,1)),yields);
    }
    static PlanningBudget fresh() {
        return new PlanningBudget(0,1_000_000,1_000_000,8192,64L<<20,()->false,System::nanoTime,true);
    }
    static void check(GraphPlan<String> p, List<GraphRecipe<String>> recipes,boolean keep) {
        if (p==null || p.feasible() || p.amount()!=3 || !p.target().equals("G") ||
                !p.missingExact().equals(Map.of("R",BigInteger.ONE)) ||
                p.missingBoundary("R").source()==GraphPlan.MissingSource.TERMINAL_UNDER_CURRENT_COVERAGE)
            throw new AssertionError("Wrong startup receipt: "+(p==null?null:p.result()+" "+p.missingExact()+" "+p.missingBoundary("R")));
        var funded=p.fundedForVerification();
        PlanVerifier.verify(funded);
        PlanVerifier.verifyRuntimeInventory(funded);
        var b=fresh();
        var c=new GraphCompiler<>(recipes);
        var replay=new RefillWitnessCheck<>(c,Map.of(),Set.of(),Map.of(),Set.of(),false,b);
        try {
            while(!replay.step(p)) {}
            if (!replay.accepted()) throw new AssertionError("Incorrect billing against empty stock");
        } finally { replay.reset(); }
        if (keep) {
            try(var guard=new SeedStartupGuard<>(c.verificationCatalog(),SequenceSummary.of(p.steps(),p.recipes()),
                    Map.of(),p.seeds(),Set.of(),"G",3,b)) {
                while(!guard.step()) {}
                if (!guard.lost().isEmpty()) throw new AssertionError("Startup obligation lost "+guard.lost());
            }
        }
        if(b.reservedBytes()!=0)throw new AssertionError("checker leaked");
    }
    @SuppressWarnings("unchecked")
    static void run(String mode) throws Exception {
        boolean keep=mode.startsWith("preserve");
        var rules=List.of(rule("collect","W",Map.of("R",1L)),rule("work","R",Map.of("X",1L,"W",1L)),
                rule("finish","X",Map.of("G",1L)));
        var b=fresh();
        var w=new GraphPlanningWork<>(new GraphCompiler<>(rules),"G",3,Map.of(),keep,false,b);
        try {
            while(get(w,"series")==null) if(w.step())throw new AssertionError("No natural pool entry "+b.diagnostics());
            var child=(SeriesBatchAllocation<String>)get(w,"series");
            if (mode.endsWith("Before")) {
                while(!child.step()) {}
            } else {
                while(get(w,"series")!=null) if(w.step())throw new AssertionError("No natural receipt point");
            }
            if(!child.minimumShortfall() || !child.hasReturns())throw new AssertionError("Missing exact pool proof "+b.diagnostics());
            var p=child.result();
            check(p,rules,keep);
            GraphPlan<String> result;
            if(mode.endsWith("Full")) {
                while(!w.step()) {}
                result=w.result();
            } else {
                boolean memory=mode.endsWith("Memory");
                if(!memory)b.charge(b.remainingWork());
                long paid=b.nodes();
                result=w.limited(new PlanningBudget.Exhausted(memory?PlanningBudget.Limit.MEMORY_LIMIT:PlanningBudget.Limit.SEARCH_LIMIT));
                if(paid!=b.nodes())throw new AssertionError("Unbudgeted work");
            }
            check(result,rules,keep);
            if(!w.originalProofComplete())throw new AssertionError("No initial stock and neither collect nor work can start");
        } finally {
            w.close();
            if (b.reservedBytes()!=0) throw new AssertionError("Leak "+b.reservedBytes());
        }
    }
    public static void main(String[] args) throws Exception {
        if(args.length==0)args="ordinaryFull ordinaryBefore ordinaryAfter ordinaryMemory preserveFull preserveBefore preserveAfter preserveMemory".split(" ");
        for(String mode:args)run(mode);
    }
}
