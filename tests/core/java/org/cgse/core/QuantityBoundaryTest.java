// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;

/** The exact last supplier of the target has already contributed to its upper
 * bound. No later supplier of an unrelated item can change that bound. */
public final class QuantityBoundaryTest {
    private static final long LARGE = 1_000_000, MEMORY = 16L << 20;
    private static GraphRecipe<String> press(String id, String source, String out) {
        return new GraphRecipe<>(id,id,List.of(new GraphRecipe.Slot<>(source,1)),Map.of(out,1L));
    }

    public static void main(String[] args) {
        for (String mode : List.of("owner", "direct", "short", "tail", "spare")) {
            run(mode);
            run(mode + "old");
        }
    }

    private static void run(String m) {
        boolean next=!m.endsWith("old"), spare=m.startsWith("spare");
        boolean shortByOne=m.startsWith("short"), wide=m.startsWith("tail");
        int extra=wide ? 127 : 0;
        var recipes=new ArrayList<GraphRecipe<String>>();
        recipes.add(press("plate","ore","T"));
        for(int i=0;i<extra;i++) recipes.add(press("side"+i,"ore","X"+i));
        if(spare) recipes.add(press("spare","dust","T"));
        var c=new GraphCompiler<>(recipes);
        // One scan per recipe costs the phase check and two ports. One final
        // check seeds the raw material queue. One activation visits both ports.
        long cap=3L*recipes.size()+1+3;
        boolean direct=m.startsWith("direct") || wide || spare;
        if(direct) {
            var b=new PlanningBudget(0,spare?LARGE:cap,LARGE,0,MEMORY,()->false,()->1L,next);
            Map<String,Long> stock=spare ? Map.of("dust",1L) : Map.of();
            var q=new QuantityAnalysis<>(c,"T",1,stock,Set.of(),Map.of(),Set.of(),b);
            try {
                while(!q.step()) {}
                if(q.blocked()==spare) throw new AssertionError("invalid quantity proof");
            } finally {
                q.discard();
                if(b.reservedBytes()!=0) throw new AssertionError("leak "+b.reservedBytes());
            }
            return;
        }
        var b=new PlanningBudget(0,LARGE,LARGE,0,MEMORY,()->false,()->1L,next);
        var owner=new GraphPlanningWork<>(c,"T",1,Map.<String,Long>of(),false,false,b).missingPreview(false);
        try {
            while(!b.diagnostics().contains("region_solve@")) {
                if(owner.step()) throw new AssertionError("fixture missed region");
            }
            if(owner.step()) throw new AssertionError("fixture missed quantity");
            // The parent dispatches work. Only the quantity steps spend
            // search units. A proof must land on the very last paid step.
            long grant=cap-(shortByOne?1:0);
            if(!m.startsWith("control")) b.charge(LARGE-b.searchWork()-grant);
            while(!owner.step()) {}
            var p=owner.result();
            if(b.remainingWork()!=0) throw new AssertionError("missed exact boundary");
            if(shortByOne) {
                if(p.result()!=GraphPlan.Result.SEARCH_LIMIT || owner.originalProofComplete())
                    throw new AssertionError("unpaid bound");
            } else if(p.result()!=GraphPlan.Result.INFEASIBLE || !owner.originalProofComplete())
                throw new AssertionError("lost all-supplier proof");
        } finally {
            owner.close();
            if(b.reservedBytes()!=0) throw new AssertionError("leak "+b.reservedBytes());
        }
    }
}
