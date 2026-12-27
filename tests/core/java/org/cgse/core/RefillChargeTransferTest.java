// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;

/** A borrowed suffix is scratch storage even when the returned plan is retained. */
public final class RefillChargeTransferTest {
    private static void run(String mode) {
        boolean paid = mode.equals("paid");
        var make = new GraphRecipe<>("make","make", List.of(new GraphRecipe.Slot<>("A",1L),
                new GraphRecipe.Slot<>("R",1L)),Map.of("A",1L,"T",1L));
        var c = new GraphCompiler<>(List.of(make));
        var stock = paid ? make.inputs() : Map.of("A",1L);
        var p = new GraphPlan<>("T",1,true,new PlanStep.Batch("make",1),Map.of("make",make),
                make.inputs(),Map.of("A",1L),paid ? Map.of() : Map.of("R",1L),
                paid ? GraphPlan.Result.FEASIBLE_NOT_PROVEN_OPTIMAL : GraphPlan.Result.MISSING_INPUT,0,0);
        PlanVerifier.verify(p.fundedForVerification());
        var b = new PlanningBudget(0,1_000_000,64L<<20,()->false,System::nanoTime);
        long sibling = 97;
        b.reserve(sibling);
        long charge;
        try (var expansion = new MissingMaterialExpansion<>(c,p,stock,Set.of(),Set.of(),true,false,b)
                .refineSources(false).refineCycles(false)) {
            if (!mode.equals("control")) {
                expansion.reuseSuffix(p, SequenceSummary.of(p.steps(),p.recipes()));
                if (b.reservedBytes()<=sibling) throw new AssertionError("borrowed suffix not retained");
            }
            while (!expansion.step()) {}
            var answer = expansion.result();
            if (answer.feasible()!=paid || !answer.missing().equals(p.missing())) throw new AssertionError("bill");
            PlanVerifier.verify(answer.fundedForVerification());
            charge=expansion.takeResultCharge();
            if (expansion.takeResultCharge()!=0) throw new AssertionError("charge transferred twice");
            System.out.println(mode+" work="+b.nodes()+" result="+answer.result()+" charge="+charge+" live="+b.reservedBytes());
        }
        if (b.reservedBytes()!=charge+sibling) throw new AssertionError("borrowed memory transferred");
        b.release(charge);
        b.release(sibling);
        if (b.reservedBytes()!=0) throw new AssertionError("leak");
    }

    public static void main(String[] args) {
        for (String mode: args.length==0 ? new String[]{"control","bill","paid"} : args) run(mode);
    }
}
