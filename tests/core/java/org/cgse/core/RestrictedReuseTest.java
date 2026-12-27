// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;

/** A projected refill arm must not revive an excluded binding or an excluded restart producer. */
public final class RestrictedReuseTest {
    private static void run(String mode) {
        var consume = new GraphRecipe<>("consume","consume",List.of(new GraphRecipe.Slot<>("A",1)),Map.of("T",1L));
        var grow = new GraphRecipe<>("grow","grow",List.of(new GraphRecipe.Slot<>("A",1),new GraphRecipe.Slot<>("ore",1)),Map.of("A",2L));
        var backup = new GraphRecipe<>("backup","backup",List.of(new GraphRecipe.Slot<>("X",1)),Map.of("A",1L));
        var c = new GraphCompiler<>(List.of(consume,grow,backup));
        Set<String> excluded = switch(mode) {
            case "all","mandatory" -> Set.of();
            case "recipe" -> Set.of("consume");
            case "raw" -> Set.of("grow","backup");
            default -> Set.of("backup");
        };
        boolean preserve = !mode.equals("spend");
        var stock = Map.of("A",1L);
        var paid = new GraphPlan<>("T",1,preserve,new PlanStep.Batch(consume.id(),1),Map.of(consume.id(),consume),
                stock,Map.of(),Map.of(),GraphPlan.Result.FEASIBLE,0,0);
        PlanVerifier.verify(paid);
        var request = mode.equals("mandatory") ? new GraphPlan<>("T",1,true,paid.steps(),paid.recipes(),
                Map.of("A",2L),stock,stock,GraphPlan.Result.MISSING_SEED,0,0) : paid;
        PlanVerifier.verify(request.fundedForVerification());
        boolean valid=Set.of("all","raw","spend").contains(mode);
        var b = new PlanningBudget(0,2_000_000,64L<<20,()->false,System::nanoTime);
        var owner=GraphPlanningWork.refillView(c,request,stock,Set.of(),excluded,true,b).reuseCandidate(paid);
        try {
            while (!owner.step() && !b.diagnostics().contains("declined; reason=")) {}
            boolean accepted=b.diagnostics().contains("accepted; recipes=1");
            boolean declined=b.diagnostics().contains("declined; reason=");
            System.out.println(mode+" accepted="+accepted+" declined="+declined+" work="+b.nodes()+" "+b.diagnostics());
            if (accepted!=valid || declined==valid) throw new AssertionError("wrong reuse decision");
            if (accepted) PlanVerifier.verify(owner.result());
        } finally {
            owner.close();
        }
        if (b.reservedBytes()!=0) throw new AssertionError("leak");
    }

    public static void main(String[] args) {
        for (String mode : args.length==0 ? new String[]{"all","raw","spend","mandatory","restart","recipe"} : args) run(mode);
    }
}
