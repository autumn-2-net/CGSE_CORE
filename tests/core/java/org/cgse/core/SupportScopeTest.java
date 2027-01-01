// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;

/** An unavailable backup source cannot restart a productive self-loop after its last unit was spent. */
public final class SupportScopeTest {
    private static GraphRecipe<String> single(String id,String from,String to) {
        return new GraphRecipe<>(id,id,List.of(new GraphRecipe.Slot<>(from,1)),Map.of(to,1L));
    }

    private static void run(String mode) {
        var b = new PlanningBudget(0,10_000_000,128L<<20,()->false,System::nanoTime);
        var a = single("a","A","T");
        var z = single("b","B","T");
        var grow = new GraphRecipe<>("grow","grow",List.of(new GraphRecipe.Slot<>("A",1),
                new GraphRecipe.Slot<>("ore",1)),Map.of("A",2L));
        var backup = single("backup","X","A");
        var c = new GraphCompiler<>(List.of(a,z,grow,backup));
        var stock = Map.of("A",1L,"B",1L);
        Set<String> excluded = switch(mode) {
            case "all" -> Set.of();
            case "raw" -> Set.of("backup","grow");
            default -> Set.of("backup");
        };
        boolean preserve = !mode.equals("spend");
        boolean blocked = (mode.equals("blocked") || mode.equals("early"));
        boolean early = mode.equals("early");
        var word = new PlanStep.Sequence(List.of(new PlanStep.Batch("a",1),new PlanStep.Batch("b",1)));
        var summary = SequenceSummary.of(word,Map.of("a",a,"b",z));
        boolean loan;
        try(var guard = new SeedStartupGuard<>(c.verificationCatalog(),excluded,summary,stock,Map.of(),Set.of(),"T",2,b)) {
            while (!guard.step()) {}
            loan = guard.lost().getOrDefault("A",0L)!=0;
            if ((loan && preserve)!=blocked) throw new AssertionError("guard disagrees with startup oracle " + guard.lost());
        }
        GraphPlan<String> result;
        try(var pool = new GraphSupportNeighborhood<>(c,"T",2,stock,Set.of(),Map.of(),excluded,preserve,true,b,System.nanoTime())) {
            for (int i=0;i<2;i++) {
                try (var compiling = c.beginStockView("T",Set.of(),Map.of("T",i),excluded,stock.keySet(),b)) {
                    while (!compiling.step()) {}
                    var g=compiling.result();
                    try (var solve = new GraphSolve<>(g,"T",2,stock,Set.of(),Map.of(),preserve,true,
                            b,System.nanoTime(),CatalystPolicy.MINIMAL,stock).startupCatalog(c.verificationCatalog(),excluded)) {
                        while(!solve.step()) {}
                        if (solve.result().status().executable()) throw new AssertionError("a single route cannot pay for two");
                        SupportRelayTest.publish(pool, null, g,solve.result());
                    }
                }
            }
            if (!pool.beginTurn()) throw new AssertionError("support not reached");
            while (!pool.step()) if (early && pool.verifiedWitness()!=null) break;
            result=early ? pool.verifiedWitness() : pool.result();
        }
        System.out.println(mode+" work="+b.nodes()+" loan="+loan+" result="+(result==null?"-":
                result.status()+" seeds="+result.seeds()+" stock="+result.initial())+" live="+b.reservedBytes());
        if (b.reservedBytes()!=0) throw new AssertionError("leak");
        if (blocked) {
            if (result!=null && result.status().executable())
                throw new AssertionError("excluded backup was used to waive the last A loan");
        } else {
            if (result==null || !result.status().executable() || !stock.equals(result.initial())) throw new AssertionError("lost valid purchase-free solution");
            PlanVerifier.verify(result);
            PlanVerifier.verifyRuntimeInventory(result);
        }
    }

    public static void main(String[] args) {
        for (String mode : args.length==0 ? new String[]{"all","raw","spend","blocked","early"} : args) run(mode);
    }
}
