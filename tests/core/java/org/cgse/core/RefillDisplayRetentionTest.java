// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;

/** Label refresh cannot erase the prior completed source or the committed cycle view. */
public final class RefillDisplayRetentionTest {
    static PlanningBudget budget(boolean next) {
        return new PlanningBudget(0,1_000_000,1_000_000,8192,64L<<20,()->false,System::nanoTime,next);
    }

    static GraphRecipe<String> recipe(String id,String left,String right) {
        return new GraphRecipe<>(id,id,List.of(new GraphRecipe.Slot<>(left,1),new GraphRecipe.Slot<>(right,1)),Map.of("T",1L));
    }
    static GraphPlan<String> bill(GraphRecipe<String> row) {
        var p = new GraphPlan<>("T",1,false,new PlanStep.Batch(row.id(),1),Map.of(row.id(),row),
                row.inputs(),Map.of(),row.inputs(),GraphPlan.Result.MISSING_INPUT,0,0);
        PlanVerifier.verify(p.fundedForVerification());
        return p;
    }
    static int known(GraphPlan<String> p) {
        int labels=0;
        for (var key : p.missingExact().keySet()) {
            var label=p.missingBoundary(key).source();
            if (label==GraphPlan.MissingSource.TERMINAL_UNDER_CURRENT_COVERAGE) labels++;
            else if (label!=GraphPlan.MissingSource.UNASSESSED) throw new AssertionError("invented source "+label);
        }
        return labels;
    }
    static void labels(String mode) {
        var b=budget(true);
        var a=recipe("primary","A","B");
        var c=recipe("option","C","D");
        var compiler=new GraphCompiler<>(List.of(a,c));
        var both=bill(a).withAlternatives(List.of(bill(c)));
        try (var order=new RefillProducerOrder<>(compiler,List.of("A","B","C","D"),Set.of(),Set.of(),b)) {
            while (!order.step()) {}
            GraphPlan<String> paid;
            try (var first=new RefillBoundaryDiagnostics<>(both,compiler,order,b)) {
                while (!first.step()) {}
                paid=first.result();
                if (known(paid)!=2 || known(paid.alternatives().get(0))!=2) throw new AssertionError("unpaid fixture");
            }
            try (var saved=new RefillBoundaryDiagnostics.Pending<>(compiler,order,b)) {
                long held=switch(mode) {
                    case "control" -> 0;
                    case "option" -> b.availableBytes() - (2*96 + 128+320 + 96);
                    default -> b.availableBytes()-96;
                };
                b.reserve(held);
                try (var next=mode.equals("fresh") ? new RefillBoundaryDiagnostics<>(both,compiler,order,b) : saved.select(paid)) {
                    while (!next.step()) {}
                    var answer=next.result();
                    var alt=answer.alternatives().get(0);
                    System.out.println(mode+" labels="+known(answer)+"/"+known(alt)+" missing="+answer.missingExact()+"/"+alt.missingExact());
                    if (known(answer)!=(mode.equals("fresh")?1:2) || known(alt)!=(mode.equals("fresh")?0:2))
                        throw new AssertionError("lost known source or misclassified unchecked source");
                    PlanVerifier.verify(answer.fundedForVerification());
                    PlanVerifier.verify(alt.fundedForVerification());
                } finally { b.release(held); }
            }
        } finally {
            if (b.reservedBytes()!=0) throw new AssertionError("diagnostic leak");
        }
    }

    @SuppressWarnings("unchecked")
    static void cycles(String mode) throws Exception {
        var b=budget(mode.endsWith("Next"));
        var make=new GraphRecipe<>("make","make",List.of(new GraphRecipe.Slot<>("A",1),new GraphRecipe.Slot<>("feed",1)),Map.of("B",1L));
        var back=new GraphRecipe<>("return","return",List.of(new GraphRecipe.Slot<>("B",1)),Map.of("A",2L));
        var finish=new GraphRecipe<>("finish","finish",List.of(new GraphRecipe.Slot<>("A",10)),Map.of("G",1L));
        var fuel=new GraphRecipe<>("fuel","fuel",List.of(new GraphRecipe.Slot<>("ore",1)),Map.of("feed",2L));
        var compiler=new GraphCompiler<>(List.of(make,back,finish,fuel));
        var work=new CatalystPlanningWork<String>(CatalystPolicy.STOCK,b,policy ->
                new GraphPlanningWork<>(compiler,"G",1,Map.of(),false,true,b).catalysts(policy));
        var display=work.getClass().getDeclaredField("display");
        display.setAccessible(true);
        boolean reached=false;
        GraphPlan<String> answer=null;
        try {
            while (!work.step()) {
                var view=(RefillBoundaryDiagnostics<String>)display.get(work);
                if (view==null || view.result().refillCycles().isEmpty()) continue;
                reached=true;
                if (mode.startsWith("cut")) {
                    answer=work.limited(new PlanningBudget.Exhausted(PlanningBudget.Limit.SEARCH_LIMIT));
                    break;
                }
            }
            if (answer==null) answer=work.result();
            System.out.println(mode+" reached="+reached+" cycles="+answer.refillCycles().size()+" options="+
                    answer.alternatives().size()+" bill="+answer.missingExact()+" notes="+b.diagnostics());
            if (!reached) throw new AssertionError("display boundary not reached");
            if (answer.refillCycles().isEmpty() || answer.alternatives().isEmpty()) throw new AssertionError("lost paid cycle view");
            PlanVerifier.verify(answer.fundedForVerification());
            for (var option : answer.alternatives()) PlanVerifier.verify(option.fundedForVerification());
        } finally {
            work.close();
            if (b.reservedBytes()!=0) throw new AssertionError("cycle display leak");
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 0) args = ("control primary option fresh whole cut wholeNext cutNext").split(" ");
        for (String mode : args)
            if (mode.startsWith("cut") || mode.startsWith("whole")) cycles(mode); else labels(mode);
    }
}
