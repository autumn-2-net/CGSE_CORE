// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;

/** A physical improvement from RefillDirectCover has already completed its independent replay. */
public final class DirectTransferTest {
    private static GraphRecipe<String> recipe(String id, String key, long n) {
        return new GraphRecipe<>(id,id,List.of(new GraphRecipe.Slot<>(key,n)),Map.of("G",1L));
    }
    private static final GraphRecipe<String> OLD=recipe("expensive","raw",2);
    private static final GraphRecipe<String> CHEAP=recipe("cheap","raw",1);
    private static final GraphRecipe<String> SPARE=recipe("backup","spare",1);
    private static final List<GraphRecipe<String>> ALL=List.of(OLD,CHEAP,SPARE);
    private static PlanningBudget budget() {
        return new PlanningBudget(0,1_000_000,1_000_000,8192,16L<<20,()->false,System::nanoTime,true);
    }

    private static GraphPlan<String> bill(GraphRecipe<String> recipe, Map<String,Long> stock) {
        var key=recipe.inputs().keySet().iterator().next();
        return new GraphPlan<>("G",1,false,new PlanStep.Batch(recipe.id(),1),Map.of(recipe.id(),recipe),
                recipe.inputs(),Map.of(),Map.of(key,recipe.inputs().get(key)-stock.getOrDefault(key,0L)),
                GraphPlan.Result.INCOMPLETE_MODEL,0,0);
    }
    private static void valid(GraphPlan<String> p, Map<String,Long> stock, Set<String> excluded) {
        PlanVerifier.verify(p.fundedForVerification());
        var b=budget();
        var check=new RefillWitnessCheck<>(new GraphCompiler<>(ALL),stock,Set.of(),Map.of(),excluded,true,b);
        try {
            while(!check.step(p)) {}
            if(!check.accepted() || !check.netProduction(p)) throw new AssertionError("bad production " + p.missing());
        } finally { check.reset(); }
        if(b.reservedBytes()!=0) throw new AssertionError("validation leak");
    }
    private static long run(String mode) {
        boolean gap=mode.endsWith("Gap"), deny=mode.startsWith("deny");
        var stock=gap?Map.<String,Long>of():Map.of("raw",1L);
        var excluded=deny?Set.of("cheap"):Set.<String>of();
        var first=bill(OLD,stock); var spare=bill(SPARE,stock);
        valid(first,stock,excluded); valid(spare,stock,excluded);
        var control=budget();
        try(var direct=new RefillDirectCover<>(new GraphCompiler<>(ALL),first,stock,Set.of(),excluded,true,control)) {
            while(!direct.step()) {}
            var p=direct.result();
            if(deny) {
                if(p!=null) throw new AssertionError("excluded cheap entered the order");
            } else {
                if(p==null || !p.netProductionVerified() || !p.netPrefixVerified() || p.feasible()==gap ||
                        !p.patternTimes().equals(Map.of("cheap",1L))) throw new AssertionError("bad standalone direct "+control.diagnostics());
                valid(p,stock,excluded);
            }
        }
        if(control.reservedBytes()!=0) throw new AssertionError("trial leak");
        var b=budget();
        GraphPlan<String> retained;
        long paid=-1;
        try(var merge=new RefillPublication<>(first,spare,b).recheck(
                new RefillWitnessCheck<>(new GraphCompiler<>(ALL),stock,Set.of(),Map.of(),excluded,true,b))) {
            try {
                while(!merge.step()) {
                    if(paid>=0 || !b.diagnostics().contains("backward_requirements;")) continue;
                    paid=b.nodes();
                    if(mode.startsWith("yield")) break;
                    if(mode.startsWith("cut")) b.charge(b.remainingWork());
                }
            } catch(PlanningBudget.Exhausted limit) {
                if(!mode.startsWith("cut") || paid<0 || limit.limit()!=PlanningBudget.Limit.SEARCH_LIMIT) throw limit;
            }
            if (paid < 0 && mode.startsWith("cut")) b.charge(b.remainingWork());
            long before=b.nodes();
            retained=merge.result();
            if(b.nodes()!=before) throw new AssertionError("Repeated comparison after a cut");
            if (mode.startsWith("cut") && b.remainingWork() != 0)
                throw new AssertionError("No budget boundary");
            if(!deny && paid<0) {
                if(!b.diagnostics().contains("backward_requirements;") || retained.feasible()==gap)
                    throw new AssertionError("Missing direct acceptance");
                paid=before; // fundable plans return in the verification call
            }
        }
        if(b.reservedBytes()!=0) throw new AssertionError("merge leak");
        System.out.println(mode+" paid="+paid+" spent="+b.nodes()+" primary="+retained.patternTimes()+
                " missing="+retained.missing()+" options="+retained.alternatives().stream().map(GraphPlan::missing).toList()+
                " trace="+b.diagnostics());
        valid(retained,stock,excluded);
        for(var p:retained.alternatives()) valid(p,stock,excluded);
        if(deny) {
            if(retained.feasible() || retained.recipes().containsKey("cheap")) throw new AssertionError("scope");
        } else if(retained.feasible()==gap || !retained.patternTimes().equals(Map.of("cheap",1L)))
            throw new AssertionError("verified direct improvement disappeared");
        return paid;
    }

    public static void main(String[] args) {
        for (String suffix : List.of("", "Gap")) {
            long at = run("whole" + suffix);
            if (at <= 0) throw new AssertionError("Did not reach a paid result");
            run("yield" + suffix);
            run("cut" + suffix);
            run("deny" + suffix);
        }
    }
}
