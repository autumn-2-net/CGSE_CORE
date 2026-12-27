// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;

/** The full canonical proposal and the first incumbent have both been paid for before the second import. */
public final class ImportPauseTest {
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
        boolean next=mode.endsWith("Next"), cheap=mode.startsWith("cheap");
        var shortcut=cheap(cheap?4:6);
        var catalog=new ArrayList<>(CATALOG);catalog.add(shortcut);
        var c=new GraphCompiler<>(catalog);
        var incumbent=new GraphPlan<>("G",1,false,new PlanStep.Batch("shortcut",1),Map.of("shortcut",shortcut),
                shortcut.inputs(),Map.<String,Long>of(),Map.of("B",shortcut.inputs().get("B")),GraphPlan.Result.MISSING_INPUT,0,0);
        var second=new GraphPlan<>("G",1,false,new PlanStep.Batch("finish",1),Map.of("finish",CATALOG.get(2)),
                A10,Map.<String,Long>of(),A10,GraphPlan.Result.MISSING_INPUT,0,0);
        var original=incumbent.withAlternatives(List.of(second));
        // Read-only receipt query. This plan is never submitted or returned.
        var receipt=second.withAlternatives(List.of(incumbent));
        var fresh=canonical(c,next);
        var claims=rows(fresh);claims.add(incumbent);
        if(claims.size()>RefillFrontier.MAX_OPTIONS || !fresh.missing().equals(B5))
            throw new AssertionError("control capacity or primary "+fresh.missing()+" / "+claims.size());
        for(var p:claims) {
            PlanVerifier.verify(p.fundedForVerification());
            if(!check(p,c,Set.of())) throw new AssertionError("invalid reference "+p.missing());
        }
        if(!check(second,c,Set.of()))throw new AssertionError("bad second");
        boolean[] end={false}; long paid=-1;
        var b=new PlanningBudget(1000,1_000_000,1_000_000,8192,16L<<20,
                ()->false,()->end[0]?2_000_000_000L:0L,next);
        GraphPlan<String> result;
        try(var order=new RefillProducerOrder<>(c,original.missingExact().keySet(),Set.of(),Set.of(),b)) {
            while(!order.step()) {}
            try(var search=new RefillPlanningSearch<>(c,original,order,STOCK,Set.of(),Set.of(),true,false,b)
                    .retainTrades(true)) {
                while(!search.step()) {
                    if(paid>=0 || !search.checkedOptions(receipt)) continue;
                    paid=b.nodes();
                    if(mode.contains("yield"))break;
                    if(mode.contains("cut"))end[0]=true;
                }
                result=search.publication();
                if (paid < 0) throw new AssertionError("Never admitted the incumbent");
                if (!mode.contains("whole") && !search.checkedOptions(result))
                    throw new AssertionError("Transferred a partly admitted import");
            }
        }
        if(b.reservedBytes()!=0)throw new AssertionError("union leak");
        for(var p:rows(result)) {
            PlanVerifier.verify(p.fundedForVerification());
            if(!check(p,c,Set.of()) || p.feasible()) throw new AssertionError("invalid final");
        }
        for(var p:claims) if(rows(result).stream().noneMatch(q->SeedPortfolio.dominates(q,p)))
            throw new AssertionError("lost verified undominated bill "+p.initial());
    }

    public static void main(String[] args) {
        for(String mode:args.length==0?"whole wholeNext yield yieldNext cut cutNext cheap_whole cheap_wholeNext cheap_cut cheap_cutNext".split(" "):args)
            run(mode);
    }
}
