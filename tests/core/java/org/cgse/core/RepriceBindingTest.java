// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;

/** Reject a previously funded word which no longer belongs to the destination domain. */
public final class RepriceBindingTest {
    private static final List<GraphRecipe<String>> CATALOG = List.of(
            new GraphRecipe<>("make","make",List.of(new GraphRecipe.Slot<>("A",1),
                    new GraphRecipe.Slot<>("feed",1)),Map.of("B",1L)),
            new GraphRecipe<>("return","return",List.of(new GraphRecipe.Slot<>("B",1)),Map.of("A",2L)),
            new GraphRecipe<>("finish","finish",List.of(new GraphRecipe.Slot<>("A",10)),Map.of("G",1L)),
            new GraphRecipe<>("fuel","fuel",List.of(new GraphRecipe.Slot<>("ore",1)),Map.of("feed",2L)));
    private static final Map<String,Long> A10=Map.of("A",10L), B5=Map.of("B",5L);


    private static final Map<String, Long> STOCK=Map.of("Y",1L);
    private static GraphRecipe<String> cheap(long cost) {
        return new GraphRecipe<>("shortcut","shortcut",List.of(new GraphRecipe.Slot<>("B",cost),
                new GraphRecipe.Slot<>("Y",1L)),Map.of("G",1L));
    }

    private static boolean check(GraphPlan<String> p, GraphCompiler<String> c, Set<String> excluded) {
        var b=new PlanningBudget(0,100_000,8L<<20,()->false,System::nanoTime);
        var v=new RefillWitnessCheck<>(c,STOCK,Set.of(),Map.of(),excluded,true,b);
        try {
            while(!v.reprice(p)) {}
            return v.accepted() && v.netProduction(p);
        } finally {v.reset();if(b.reservedBytes()!=0) throw new AssertionError("check leak");}
    }

    private static List<GraphPlan<String>> rows(GraphPlan<String> root) {
        var out=new ArrayList<GraphPlan<String>>();out.add(root);out.addAll(root.alternatives());return out;
    }

    private static void run(String mode, boolean reverse) {
        var shortRoute=cheap(4);
        var oldRows=new ArrayList<>(CATALOG);oldRows.add(shortRoute);
        var source=new GraphCompiler<>(oldRows);
        var destination=new ArrayList<>(CATALOG);
        boolean alias=mode.startsWith("alias"), gone=mode.startsWith("gone"), denied=mode.startsWith("deny");
        if(!gone) destination.add(alias?cheap(6):shortRoute);
        var c=new GraphCompiler<>(destination);
        Set<String> excluded=denied?Set.of("shortcut"):Set.of();
        PlanStep finish=new PlanStep.Batch("finish",1);
        var ring=new PlanStep.Sequence(List.of(new PlanStep.Batch("return",5),finish));
        var first=new GraphPlan<>("G",1,false,ring,Map.of("return",CATALOG.get(1),"finish",CATALOG.get(2)),
                B5,Map.of(),B5,GraphPlan.Result.MISSING_SEED,0,0);
        var other=new GraphPlan<>("G",1,false,new PlanStep.Batch("shortcut",1),Map.of("shortcut",shortRoute),
                shortRoute.inputs(),Map.of(),Map.of("B",4L),GraphPlan.Result.MISSING_INPUT,0,0);
        for(var p:List.of(first,other)) {
            PlanVerifier.verify(p.fundedForVerification());
            if(!check(p,source,Set.of())) throw new AssertionError("bad source");
            p.markNetProductionVerified();
        }
        if(SeedPortfolio.dominates(other,first) || SeedPortfolio.dominates(first,other))
            throw new AssertionError("not a real material trade");
        if(!check(first,c,excluded) || check(other,c,excluded)==(alias||denied||gone))
            throw new AssertionError("scope control");
        var archive = reverse ? other.withAlternatives(List.of(first)) : first.withAlternatives(List.of(other));
        var expired=new boolean[1];
        var b=new PlanningBudget(1000,1_000_000,1_000_000,8192,16L<<20,()->false,
                ()->expired[0]?2_000_000_000L:0L,mode.endsWith("Next"));
        try(var order=new RefillProducerOrder<>(c,archive.missingExact().keySet(),Set.of(),excluded,b)) {
            while(!order.step()) {}
            try(var search=new RefillPlanningSearch<>(c,archive,order,STOCK,Set.of(),excluded,true,false,b)
                    .retainTrades(true)) {
                while (!search.step()) {
                    var current = search.result();
                    if (mode.contains("Cut") && (reverse ? !current.alternatives().contains(first) :
                            current.recipes().get("shortcut") == shortRoute)) expired[0] = true;
                }
                var result=search.result();
                for(var p:rows(result)) if(!check(p,c,excluded)) throw new AssertionError(
                        (p==result?"primary":"option")+" reintroduced rejected "+p.recipes().keySet());
            }
        }
        if(b.reservedBytes()!=0) throw new AssertionError("charge leak");
    }

    public static void main(String[] args) {
        for(String mode:args.length==0?"allowed allowedNext deny denyNext gone alias aliasCut denyCut".split(" ") : args) {
            run(mode, false);
            run(mode, true);
        }
    }
}
