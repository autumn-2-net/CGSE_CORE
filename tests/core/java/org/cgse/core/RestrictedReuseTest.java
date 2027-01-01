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
                stock,Map.of(),Map.of(),PlanningStatus.funded(),0,0);
        PlanVerifier.verify(paid);
        var request = mode.equals("mandatory") ? new GraphPlan<>("T",1,true,paid.steps(),paid.recipes(),
                Map.of("A",2L),stock,stock,PlanningStatus.refill(true),0,0) : paid;
        PlanVerifier.verify(request.fundedForVerification());
        boolean valid=Set.of("all","raw","spend").contains(mode);
        var b = new PlanningBudget(0,2_000_000,64L<<20,()->false,System::nanoTime);
        try (var replay = new PlanReuseVerification<>(paid, c, request.target(), request.amount(),
                stock, Set.of(), request.seeds(), preserve, true, b, System.nanoTime(), excluded)) {
            while (!replay.step()) { }
            var answer = replay.result();
            if ((answer != null) != valid) throw new AssertionError("wrong stock or restart contract " + mode);
            if (answer != null) {
                if (!answer.status().executable() || !answer.patternTimes().equals(Map.of("consume", 1L)) ||
                        !answer.initial().equals(stock) || !answer.seeds().equals(request.seeds()))
                    throw new AssertionError("Unpriced replay " + mode);
                PlanVerifier.verify(answer);
                PlanVerifier.verifyRuntimeInventory(answer);
            }
        }
        if (b.reservedBytes()!=0) throw new AssertionError("leak");
    }

    public static void main(String[] args) {
        for (String mode : args.length==0 ? new String[]{"all","raw","spend","mandatory","restart","recipe"} : args) run(mode);
    }
}
