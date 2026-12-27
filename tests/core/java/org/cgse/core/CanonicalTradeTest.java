// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;

/** A cheaper single-key leader need not dominate a different stock trade. */
public final class CanonicalTradeTest {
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

    private static PlanningBudget budget(boolean next) {
        return new PlanningBudget(0,1_000_000,1_000_000,8192,16L<<20,()->false,System::nanoTime,next);
    }

    private static GraphPlan<String> canonical(GraphCompiler<String> compiler, boolean next) {
        var b=budget(next);
        GraphPlan<String> result;
        try(var fresh=MissingMaterialExpansion.fromRequest(compiler,"G",1,STOCK,
                Set.of(),Map.of(),Set.of(),false,true,b).refineSources(false).refineCycles(true).deferDiagnostics()) {
            while(!fresh.step()) {}
            try(var norm=new RefillDeficitNormalization<>(fresh.result(),STOCK,Set.of(),false,b)
                    .recheckOptions(new RefillWitnessCheck<>(compiler,STOCK,Set.of(),Map.of(),Set.of(),true,b))) {
                while(!norm.step()) {}
                result=norm.result();
            }
        }
        if(b.reservedBytes()!=0) throw new AssertionError("fresh leak");
        return result;
    }

    private static void run(String mode) {
        boolean next=mode.endsWith("Next");
        var shortcut=cheap(mode.startsWith("tie")?5:mode.startsWith("worse")?6:4);
        var catalog=new ArrayList<>(CATALOG);
        if(mode.startsWith("reverse"))catalog.add(0,shortcut);else catalog.add(shortcut);
        var c=new GraphCompiler<>(catalog);
        var incumbent=new GraphPlan<>("G",1,false,new PlanStep.Batch("shortcut",1),Map.of("shortcut",shortcut),
                shortcut.inputs(),Map.<String,Long>of(),Map.of("B",shortcut.inputs().get("B")),GraphPlan.Result.MISSING_INPUT,0,0);
        var fresh=canonical(c,next);
        var union=rows(fresh); union.add(incumbent);
        if(union.size()>1+RefillFrontier.MAX_OPTIONS)throw new AssertionError("capacity");
        for(var p:union) {
            PlanVerifier.verify(p.fundedForVerification());
            if(!check(p,c,Set.of())) throw new AssertionError("invalid reference "+p.missing());
            p.markNetProductionVerified();
        }
        var b=budget(next); GraphPlan<String> result;
        try(var order=new RefillProducerOrder<>(c,incumbent.missingExact().keySet(),Set.of(),Set.of(),b)) {
            while(!order.step()) {}
            try(var search=new RefillPlanningSearch<>(c,incumbent,order,STOCK,Set.of(),Set.of(),true,false,b)
                    .retainTrades(true)) {
                while (!search.step()) {
                    if (rows(search.result()).stream().noneMatch(p -> SeedPortfolio.dominates(p, incumbent)))
                        throw new AssertionError("Paused merge discarded the incumbent " + mode);
                }
                result=search.result();
            }
        }
        if(b.reservedBytes()!=0)throw new AssertionError("union leak");
        for(var p:rows(result)) {
            PlanVerifier.verify(p.fundedForVerification());
            if(!check(p,c,Set.of())) throw new AssertionError("invalid final");
        }
        for(var p:union) if(rows(result).stream().noneMatch(q->SeedPortfolio.dominates(q,p)))
            throw new AssertionError("lost verified incomparable bill "+p.initial());
    }

    public static void main(String[] args) {
        for(String mode:args.length==0?"better betterNext tie tieNext worse worseNext reverse reverseNext".split(" "):args)
            run(mode);
    }
}
