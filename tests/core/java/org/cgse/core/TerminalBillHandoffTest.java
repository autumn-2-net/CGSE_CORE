// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;
import java.math.BigInteger;

public final class TerminalBillHandoffTest {
    static GraphRecipe<String> rule(String id, String out, long count, String in, long cost) {
        return new GraphRecipe<>(id,id,List.of(new GraphRecipe.Slot<>(in,cost)),Map.of(out,count));
    }
    static void set(Object owner,String key,Object value) throws Exception {
        var f=owner.getClass().getDeclaredField(key);f.setAccessible(true);f.set(owner,value);
    }
    static void run(String tag,int phase,boolean enough,boolean collect) throws Exception {
        long n=20;
        var rules=new ArrayList<GraphRecipe<String>>();
        var stock=PlanningInventory.snapshot(Map.of("feed",n*5-(enough?0:1)));
        if (phase==29) {
            for(var side:List.of("A","B")){
                long price=side.equals("A")?2:3;
                for(int i=0;i<2;i++){
                    String key = side+i;
                    rules.add(rule("mid"+key,key,1,"feed",price+i));
                    rules.add(rule("end"+key,side,1,key,1));
                }
            }
        } else rules.add(new GraphRecipe<>("both","both",List.of(new GraphRecipe.Slot<>("feed",5)),
                Map.of("A",1L,"B",1L)));
        rules.add(new GraphRecipe<>("finish","finish",List.of(new GraphRecipe.Slot<>("A",1),
                new GraphRecipe.Slot<>("B",1)),Map.of("T",1L)));
        var compiler=new GraphCompiler<>(rules);
        var b=new PlanningBudget(0,1_000_000,1_000_000,8192,64L<<20,()->false,System::nanoTime,true);
        var w=new GraphPlanningWork<>(compiler,"T",n,stock,false,true,b);
        try {
            set(w,"phase",phase);
            var field=GraphPlanningWork.class.getDeclaredField("external");
            field.setAccessible(true);
            @SuppressWarnings("unchecked")
            var external=(Set<String>)field.get(w);
            GraphPlan<String> p;
            AllocationSearch.Candidate<String> receipt;
            if(phase==29){
                var child=new SeriesBatchAllocation<>(compiler,"T",n,stock,Map.of(),external,true,false,b,System.nanoTime());
                set(w,"series",child);
                while(!child.step()) {}
                p=child.result(); receipt=child.assembly();
            } else {
                var child=new BalanceTrial<>(compiler,"T",n,stock,external,false,true,b,System.nanoTime());
                set(w,"balance",child);
                while(!child.step()) {}
                p=child.result(); receipt=child.assembly();
            }
            if (p==null || p.feasible()!=enough) throw new AssertionError("no published child "+b.diagnostics());
            PlanVerifier.verify(p.fundedForVerification());
            var expected=enough? Map.of():Map.of("feed",BigInteger.ONE);
            if (!p.missingExact().equals(expected)) throw new AssertionError("oracular price mismatch "+p.missingExact());
            if (!enough) {
                if (!receipt.checkedBill(p,compiler,stock,external) ||
                        receipt.checkedBill(p,compiler,Map.of("feed",n*5),external) ||
                        receipt.checkedBill(p,new GraphCompiler<>(rules),stock,external) ||
                        receipt.checkedBill(p,compiler,stock,Set.of("feed")))
                    throw new AssertionError("Bill escaped the captured contract");
            }
            if(collect&&w.step())throw new AssertionError("handoff skipped");
            long before=b.nodes();
            var retained=w.limited(new PlanningBudget.Exhausted(PlanningBudget.Limit.SEARCH_LIMIT));
            if (before!=b.nodes()||retained.feasible()!=enough||!retained.missingExact().equals(expected))
                throw new AssertionError("dropped "+tag+" "+retained.result()+" "+retained.missingExact()+" "+w.originalProofComplete());
            PlanVerifier.verify(retained.fundedForVerification());
        } finally {
            w.close();
            if(b.reservedBytes()!=0)throw new AssertionError("memory "+b.reservedBytes());
        }
    }
    public static void main(String[] args)throws Exception {
        for (int phase : new int[]{29, 31}) {
            for (boolean funded : new boolean[]{false, true}) {
                for (boolean advanced : new boolean[]{false, true})
                    run("phase=" + phase + " funded=" + funded + " advanced=" + advanced, phase, funded, advanced);
            }
        }
    }
}
