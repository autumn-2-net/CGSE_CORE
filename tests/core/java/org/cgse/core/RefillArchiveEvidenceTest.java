// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** Compare equal paid witnesses as a primary or as a non-dominated option. */
public final class RefillArchiveEvidenceTest {
    private static GraphPlan<String> paid(String k) {
        var r=new GraphRecipe<>("from"+k,"from"+k,List.of(new GraphRecipe.Slot<>(k,1)),Map.of("G",1L));
        var plan=new GraphPlan<>("G",1,false,new PlanStep.Batch("from"+k,1),Map.of("from"+k,r),
                Map.of(k,1L),Map.of(),Map.of(k,1L),PlanningStatus.refill(false),0,0);
        PlanVerifier.verify(plan.fundedForVerification());
        return plan;
    }
    private static GraphPlan<String> merge(GraphPlan<String> a,GraphPlan<String> b) {
        var budget=new PlanningBudget(0,10000,()->false);
        try (var join=new RefillPublication<>(a,b,budget)) {
            while(!join.step()) {}
            return join.result();
        }
    }
    private static void run(String mode) {
        var y=paid("Y");
        // One legal paid sequence, two *local* reporting stages. No inventory
        // proof is imported. Empty opening inventory cannot fire X, Y or Z.
        var early=y.reportedInDomain(PlanningStatus.refill(false).in(PlanningStatus.Model.INCOMPLETE),0,0);
        var first=mode.equals("reverse")?y:early;
        var second=first==y?early:y;
        GraphPlan<String> option;
        if(mode.equals("primary")) option=merge(first,second);
        else {
            var result=merge(paid("X").withAlternatives(List.of(first)),
                             paid("Z").withAlternatives(List.of(second)));
            var used=new HashSet<>(result.missingExact().keySet());
            if(result.alternatives().size()!=2) throw new AssertionError("truncated archive");
            for(var a:result.alternatives()) {
                PlanVerifier.verify(a.fundedForVerification());
                used.addAll(a.missingExact().keySet());
            }
            if(!used.equals(Set.of("X","Y","Z"))) throw new AssertionError("missing tradeoff "+used);
            option=result.alternatives().stream()
                    .filter(a->a.missingExact().equals(Map.of("Y",BigInteger.ONE))).findFirst().orElseThrow();
        }
        System.out.println(mode+" Y="+option.status()+" paid="+option.missingExact());
        if(!PlanRetention.sameWitness(y,option) || option.status().plan() != PlanningStatus.Plan.REFILL)
            throw new AssertionError("equal paid Y retained early condition instead of completed result");
    }
    public static void main(String[] args) {
        for (String mode:args.length==0?new String[]{"primary","reverse","option"}:args) run(mode);
    }
}
