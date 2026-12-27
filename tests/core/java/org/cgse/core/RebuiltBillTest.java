// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;

/** Independent reconstruction of B5 has equal quantities but distinct step, list and map identities. */
public final class RebuiltBillTest {
    private static final List<GraphRecipe<String>> CATALOG = List.of(
            new GraphRecipe<>("make","make",List.of(new GraphRecipe.Slot<>("A",1),
                    new GraphRecipe.Slot<>("feed",1)),Map.of("B",1L)),
            new GraphRecipe<>("return","return",List.of(new GraphRecipe.Slot<>("B",1)),Map.of("A",2L)),
            new GraphRecipe<>("finish","finish",List.of(new GraphRecipe.Slot<>("A",10)),Map.of("G",1L)),
            new GraphRecipe<>("fuel","fuel",List.of(new GraphRecipe.Slot<>("ore",1)),Map.of("feed",2L)));
    private static final Map<String,Long> A10=Map.of("A",10L), B5=Map.of("B",5L);

    private static GraphPlan<String> bill(boolean viaB) {
        var bindings=new LinkedHashMap<String,GraphRecipe<String>>();
        if(viaB) bindings.put("return",CATALOG.get(1));
        bindings.put("finish",CATALOG.get(2));
        PlanStep finish=new PlanStep.Batch("finish",1);
        PlanStep word=viaB?new PlanStep.Sequence(List.of(new PlanStep.Batch("return",5),finish)):finish;
        var gap=viaB?B5:A10;
        var p=new GraphPlan<>("G",1,false,word,bindings,gap,Map.of(),gap,GraphPlan.Result.MISSING_SEED,0,0);
        check(p);
        p.markNetProductionVerified();
        return p;
    }

    private static void check(GraphPlan<String> p) {
        var b = new PlanningBudget(0,100_000,8L<<20,()->false,System::nanoTime);
        var v = new RefillWitnessCheck<>(new GraphCompiler<>(CATALOG),Map.of(),Set.of(),Map.of(),Set.of(),true,b);
        try {
            while(!v.step(p)) {}
            if(!v.accepted() || !v.netProduction(p) || p.feasible() || !p.seeds().isEmpty() || !p.target().equals("G"))
                throw new AssertionError("noncanonical word "+p.missing());
            PlanVerifier.verify(p.fundedForVerification());
        } finally {v.reset(); if(b.reservedBytes()!=0) throw new AssertionError("replay leak");}
    }

    private static List<GraphPlan<String>> rows(GraphPlan<String> p) {
        var out=new ArrayList<GraphPlan<String>>();
        out.add(p);out.addAll(p.alternatives());return out;
    }

    private static boolean keeps(GraphPlan<String> base,GraphPlan<String> now) {
        for(var old:rows(base)) if(rows(now).stream().noneMatch(p->SeedPortfolio.dominates(p,old))) return false;
        return true;
    }

    private static GraphPlan<String> split() {
        var word=new PlanStep.Sequence(List.of(new PlanStep.Batch("return",1),new PlanStep.Batch("finish",1)));
        var gap=Map.of("B",1L,"A",8L);
        var p=new GraphPlan<>("G",1,false,word,Map.of("return",CATALOG.get(1),"finish",CATALOG.get(2)),
                gap,Map.of(),gap,GraphPlan.Result.MISSING_SEED,0,0);
        check(p);
        p.markNetProductionVerified();
        return p;
    }

    private static boolean duplicate(GraphPlan<String> p) {
        var list=rows(p);
        for(int i=0;i<list.size();i++) for(int j=i+1;j<list.size();j++) {
            var a=list.get(i);var b=list.get(j);
            if(SeedPortfolio.dominates(a,b) && SeedPortfolio.dominates(b,a) &&
                    a.patternTimesExact().equals(b.patternTimesExact())) return true;
        }
        return false;
    }

    private static void run(String mode, boolean reverse) {
        var first = bill(!reverse).withAlternatives(mode.startsWith("wide")
                ? List.of(bill(reverse), split()) : List.of(bill(reverse)));
        var c=new GraphCompiler<>(CATALOG);
        boolean[] expired={false};
        var b=new PlanningBudget(1000,1_000_000,1_000_000,8192,16L<<20,
                ()->false,()->expired[0]?2_000_000_000L:0L,mode.endsWith("Next"));
        try(var order=new RefillProducerOrder<>(c,first.missingExact().keySet(),Set.of(),Set.of(),b)) {
            while(!order.step()) {}
            try(var search=new RefillPlanningSearch<>(c,first,order,Map.of(),Set.of(),Set.of(),true,false,b)
                    .retainTrades(true)) {
                while (!search.step()) {
                    var now = search.result();
                    if (duplicate(now) || !keeps(first, now)) throw new AssertionError("Non-atomic replacement");
                    if (!mode.contains("whole") && now != first) expired[0] = true;
                }
                if (!mode.contains("whole") && !expired[0]) throw new AssertionError("Missed replacement");
                var p=search.result();
                rows(p).forEach(RebuiltBillTest::check);
                if(!keeps(first,p)) throw new AssertionError("Duplicate consumed a place and evicted a paid alternative");
                if(duplicate(p)) throw new AssertionError("Same execution counts, reserves and bill occur twice");
            }
        }
        if(b.reservedBytes()!=0) throw new AssertionError("ledger leak");
    }

    public static void main(String[] args) {
        for(String mode:args.length==0?"whole wholeNext widewhole widewholeNext cut cutNext wide wideNext".split(" ") : args) {
            run(mode, false);
            run(mode, true);
        }
    }
}
