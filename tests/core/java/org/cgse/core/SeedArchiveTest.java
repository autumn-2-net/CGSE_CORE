// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;
import java.util.concurrent.CancellationException;

/** The incoming frontier has been checked in the same compiler, stock and final-seed scope. */
public final class SeedArchiveTest {
    private static final Map<String,Long> STOCK=Map.of("tool",1L);
    private static GraphRecipe<String> recipe(String id) {
        return new GraphRecipe<>(id,id,List.of(new GraphRecipe.Slot<>("tool",1),
                new GraphRecipe.Slot<>(id,1)),Map.of("tool",1L,"G",1L));
    }
    private static final GraphRecipe<String> X=recipe("X"),Y=recipe("Y");
    private static final GraphCompiler<String> C=new GraphCompiler<>(List.of(X,Y));
    private static GraphPlan<String> candidate(GraphRecipe<String> r) {
        var word=new PlanStep.Batch(r.id(),1);
        return new GraphPlan<>("G",1,true,word,Map.of(r.id(),r),r.inputs(),STOCK,Map.of(r.id(),1L),
                GraphPlan.Result.MISSING_INPUT,0,0);
    }
    private static RefillWitnessCheck<String> checker(PlanningBudget b) {
        return new RefillWitnessCheck<>(C,STOCK,Set.of(),STOCK,Set.of(),true,b);
    }
    private static void verify(GraphPlan<String> p) {
        if(p.feasible() || !p.seeds().equals(STOCK) || !"G".equals(p.target()) || p.amount()!=1 || !p.preserveSeeds())
            throw new AssertionError("wrong scope");
        var b=new PlanningBudget(0,100_000,8L<<20,()->false,System::nanoTime);
        var check=checker(b);
        try {
            while(!check.step(p)) {}
            if(!check.accepted() || !check.netProduction(p)) throw new AssertionError("not funded");
            p.markNetProductionVerified();
            PlanVerifier.verify(p.fundedForVerification());
        } finally { check.reset(); if (b.reservedBytes() != 0) throw new AssertionError("replay leak");}
    }
    private static void run(String mode) {
        var b=new PlanningBudget(0,100_000,100_000,8192,8L<<20,()->false,System::nanoTime,mode.endsWith("Next"));
        var x=candidate(X);var y=candidate(Y);
        verify(x);verify(y);
        GraphPlan<String> archive;
        try(var join=new RefillPublication<>(x,y,b).recheck(checker(b))) {
            while(!join.step()) {}
            archive=join.result();
        }
        if(archive.alternatives().size()!=1) throw new AssertionError("precondition");
        GraphPlan<String> answer=archive;
        try(var portfolio=new SeedPortfolio<>(C,archive,STOCK,STOCK,Set.of(),Set.of(),true,b)) {
            if(mode.startsWith("cancel")) {
                b.cancel();
                try { portfolio.step(); throw new AssertionError("swallowed cancellation"); }
                catch(CancellationException expected) {}
            } else if(!mode.startsWith("control")) {
                if(mode.startsWith("whole")) while(!portfolio.step()) {}
                if(mode.startsWith("yield")) portfolio.step();
                if(mode.startsWith("limit")) {
                    b.charge(b.remainingWork());
                    try { portfolio.step(); }
                    catch(PlanningBudget.Exhausted ex) {if(ex.limit()!=PlanningBudget.Limit.SEARCH_LIMIT) throw ex;}
                }
                answer=portfolio.result();
            }
        }
        if(b.reservedBytes()!=0) throw new AssertionError("leak");
        var entries=new ArrayList<GraphPlan<String>>();entries.add(answer.withAlternatives(List.of()));
        entries.addAll(answer.alternatives());
        var bills=new HashSet<Map<String,Long>>();
        for(var p:entries) {
            if(!p.alternatives().isEmpty() || !bills.add(p.missing())) throw new AssertionError("nested/duplicate");
            verify(p);
        }
        if(!bills.equals(Set.of(Map.of("X",1L),Map.of("Y",1L)))) throw new AssertionError("lost equal-cost, incomparable paid bill");
    }
    public static void main(String[] args) {
        for(String mode:args.length==0?"control before yield limit whole wholeNext cancel".split(" "):args) run(mode);
    }
}
