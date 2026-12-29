// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;

/**
 * Internal contract test: a pre-approved archive is trusted only in its own binding scope.
 * Explicitly change the destination checker's catalog/exclusions; this is not a claim that
 * an ordinary frozen graph changes catalog midway through a live order.
 */
public final class ArchiveScopeTest {
    private static GraphRecipe<String> recipe(String id,long cost) {
        return new GraphRecipe<>(id,id,List.of(new GraphRecipe.Slot<>("T",1),
                new GraphRecipe.Slot<>(id,cost)),Map.of("T",2L));
    }

    private static PlanningBudget budget() {
        return new PlanningBudget(0,200_000,8L<<20,()->false,System::nanoTime);
    }

    private static boolean accepted(GraphPlan<String> p,GraphCompiler<String> compiler,
            Map<String,Long> stock,Set<String> excluded) {
        var b=budget();
        var v=new RefillWitnessCheck<>(compiler,stock,Set.of(),Map.of(),excluded,true,b);
        try {
            while(!v.step(p)) {}
            return v.accepted() && v.netProduction(p);
        } finally {v.reset(); if(b.reservedBytes()!=0) throw new AssertionError("leaked check");}
    }

    private static GraphPlan<String> old(GraphRecipe<String> r, GraphCompiler<String> c,Map<String,Long> held) {
        var need=new LinkedHashMap<>(r.inputs());
        held.keySet().forEach(need::remove);
        var p=new GraphPlan<>("T",1,false,new PlanStep.Batch(r.id(),1),Map.of(r.id(),r),r.inputs(),
                Map.of(),need,GraphPlan.Result.INCOMPLETE_MODEL,0,0);
        if(!accepted(p,c,held,Set.of())) throw new AssertionError("invalid source");
        p.markNetProductionVerified();
        return p;
    }

    private static void run(String mode) {
        boolean alias=mode.startsWith("alias"), publication=mode.startsWith("publish");
        boolean denied=mode.startsWith("denied") || publication;
        var x=recipe("X",1);
        var y=recipe("Y",1);
        var before=new GraphCompiler<>(List.of(x,y));
        var after=alias?new GraphCompiler<>(List.of(x,recipe("Y",2))):before;
        Set<String> excluded=denied?Set.of("Y"):Set.of();
        Map<String,Long> opening=mode.endsWith("Fund")?Map.of("X",1L,"Y",1L):
                mode.endsWith("Winner")?Map.of("Y",1L):Map.of();
        var current=new LinkedHashMap<>(opening);
        current.put("T",1L);
        var source=old(x,before,opening).withAlternatives(List.of(old(y,before,opening)));
        var b=budget();
        GraphPlan<String> result;
        try (var order = new RefillProducerOrder<>(before, Set.of("T"), Set.of(), Set.of(), b)) {
            while (!order.step()) { }
            for (var p : List.of(source, source.alternatives().get(0))) {
                var check = new RefillWitnessCheck<>(after, opening, Set.of(), Map.of(), excluded, true, b);
                check.borrow(order);
                try {
                    while (!check.step(p)) { }
                    boolean allowed = p == source || !alias && !denied;
                    if (check.accepted() != allowed || accepted(p, after, opening, excluded) != allowed)
                        throw new AssertionError("Borrowed index changed scope " + mode);
                } finally {
                    check.reset();
                }
            }
        }
        try (var norm=new RefillDeficitNormalization<>(source,current,Set.of(),false,b)
                .recheckOptions(new RefillWitnessCheck<>(after,current,Set.of(),Map.of(),excluded,true,b))) {
            while(!norm.step()) {}
            result=norm.result();
        }
        if(publication) {
            try(var join=new RefillPublication<>(result.withAlternatives(List.of()),result,b)
                    .recheck(new RefillWitnessCheck<>(after,current,Set.of(),Map.of(),excluded,true,b))) {
                while(!join.step()) {}
                result=join.result();
            }
        }
        if(b.reservedBytes()!=0) throw new AssertionError("leak");
        var rows=new ArrayList<GraphPlan<String>>();rows.add(result);rows.addAll(result.alternatives());
        for(var p:rows) {
            if(!accepted(p,after,current,excluded)) throw new AssertionError("cross-scope word "+p.recipes().keySet());
            if(p.feasible()?p.result()!=GraphPlan.Result.FEASIBLE_NOT_PROVEN_OPTIMAL:!p.conditionalPreview())
                throw new AssertionError("upgraded proof");
        }
        if(mode.equals("allowedPaid") && rows.size()!=2) throw new AssertionError("dropped admissible option");
        if(mode.equals("allowedWinner") && !result.feasible()) throw new AssertionError("dropped admissible winner");
        if(mode.equals("deniedWinner") && result.feasible()) throw new AssertionError("unauthorized winner");
    }

    public static void main(String[] args) {
        for(String mode:args.length==0?
                "allowedPaid allowedFund allowedWinner deniedWinner publishPaid publishFund deniedPaid deniedFund aliasPaid aliasFund".split(" "):args)
            run(mode);
    }
}
