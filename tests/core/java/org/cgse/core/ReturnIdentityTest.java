// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;

/** Same payment and input counts can return different reusable stock. */
public final class ReturnIdentityTest {
    private static GraphRecipe<String> recipe(String key) {
        return new GraphRecipe<>("keep"+key, "keep"+key, List.of(new GraphRecipe.Slot<>("A", 1),
                new GraphRecipe.Slot<>("B", 1), new GraphRecipe.Slot<>("R", 1)), Map.of("T", 1L, key, 1L));
    }
    private static GraphPlan<String> word(GraphRecipe<String> r, String seed) {
        return new GraphPlan<>("T", 1L, true, new PlanStep.Batch(r.id(), 1), Map.of(r.id(), r),
                Map.of("A", 1L, "B", 1L, "R", 1L), Map.of(seed, 1L), Map.of("R", 1L),
                GraphPlan.Result.MISSING_INPUT, 0, 0);
    }
    private static void run(String mode) {
        var stock=Map.of("A",1L,"B",1L);
        var a=recipe("A"); var b=recipe("B");
        var compiler=new GraphCompiler<>(List.of(a,b));
        var budget=new PlanningBudget(0,100_000,100_000,8192,8L<<20,()->false,System::nanoTime,false);
        var first=word(a,"A"); var second=word(b,"B");
        if (mode.startsWith("paid")) try(var search=new SeedPortfolio<>(compiler,first,stock,Map.of(),Set.of(),Set.of(),
                true,budget)) {
            while(!search.step()) {}
            first=search.result();
            // The portfolio now publishes the second paid return before
            // this handoff. Verify it, then also exercise two separate words.
            if(first.alternatives().size()!=1) throw new AssertionError("Lost the alternative return");
            var option=first.alternatives().get(0);
            if(!option.seeds().equals(second.seeds()) || !option.missingExact().equals(second.missingExact()) ||
                    !option.steps().equals(second.steps()) || !option.alternatives().isEmpty())
                throw new AssertionError("Changed return frontier");
            PlanVerifier.verify(option.fundedForVerification());
            if(!mode.contains("Archive")) first=first.withAlternatives(List.of());
        }
        if(!first.seeds().equals(Map.of("A",1L)) || (!mode.contains("Archive") && !first.alternatives().isEmpty()))
            throw new AssertionError("fixture changed " +first.seeds());
        var scope=new RefillWitnessCheck<>(compiler,stock,Set.of(),Map.of(),Set.of(),true,budget);
        for(var p:List.of(first,second)) {
            PlanVerifier.verify(p.fundedForVerification());
            try {
                while(!scope.reprice(p)) {}
                if(!scope.accepted() || !scope.netProduction(p)) throw new AssertionError("Unpaid");
            } finally {scope.reset();}
        }
        if(SeedPortfolio.dominates(first,second)||SeedPortfolio.dominates(second,first))
            throw new AssertionError("Not a genuine trade");
        boolean reverse=mode.endsWith("Reverse");
        var one=reverse?second:first; var two=reverse?first:second;
        GraphPlan<String> result;
        long at=budget.nodes();
        if (mode.contains("Cut")) {
            result=RefillPublication.interrupted(one,two,budget);
            if (budget.nodes()!=at) throw new AssertionError("post-limit billing");
        } else try(var merge=new RefillPublication<>(one,two,budget).recheck(scope)) {
            while(!merge.step()) {}
            result=merge.result();
        }
        if(budget.reservedBytes()!=0) throw new AssertionError("Leaked");
        var all=new ArrayList<>(List.of(result));all.addAll(result.alternatives());
        var returned=new LinkedHashSet<Map<String,Long>>();
        for(var p:all) returned.add(p.seeds());
        if(!returned.equals(Set.of(Map.of("A",1L),Map.of("B",1L))) || all.size()!=2)
            throw new AssertionError("Collapsed physically distinct returns");
    }
    public static void main(String[] args) {
        for(String mode : args.length==0 ? "whole wholeReverse paid paidReverse wholeCut paidCut paidArchive paidArchiveReverse paidArchiveCut".split(" ") : args)
            run(mode);
    }
}
