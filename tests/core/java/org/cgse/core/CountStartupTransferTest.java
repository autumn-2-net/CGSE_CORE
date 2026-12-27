// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;

/** Equality of the integer columns does not imply equality of restart obligations. */
public final class CountStartupTransferTest {
    private static GraphRecipe<String> make(String id,String from,String to) {
        return new GraphRecipe<>(id,id,List.of(new GraphRecipe.Slot<>(from,1)),Map.of(to,1L));
    }

    private static void run(String mode) {
        var a=make("a","A","T");
        var z=make("b","B","T");
        var grow=new GraphRecipe<>("grow","grow",List.of(new GraphRecipe.Slot<>("A",1),new GraphRecipe.Slot<>("ore",1)),Map.of("A",2L));
        var backup=make("backup","X","A");
        var all=List.of(a,z,grow,backup);
        var direct=List.of(a,z);
        var stock=Map.of("A",1L,"B",1L);
        var local = new GraphCompiler<>(direct,mode.equals("mode") ? GraphMode.ACYCLIC : GraphMode.FULL,all);
        List<GraphRecipe<String>> scope = switch(mode) {
            case "catalog" -> List.of(a,z,grow);
            case "copy" -> Collections.unmodifiableList(new ArrayList<>(all));
            default -> all;
        };
        var dest = new GraphCompiler<>(direct,GraphMode.FULL,scope);
        Set<String> excluded = switch(mode) {
            case "mode","excluded","spend" -> Set.of("backup");
            default -> Set.of();
        };
        Map<String,Long> seeds=mode.equals("mandatory") ? Map.of("A",1L) : Map.of();
        boolean preserve=!mode.equals("spend");
        boolean accept=Set.of("control","copy","spend").contains(mode);
        var b = new PlanningBudget(0,5_000_000,128L<<20,()->false,System::nanoTime);
        long started=System.nanoTime();
        try(var search=new IntegerCountSearch<>(local,"T",2,stock,Map.of(),Set.of(),Set.of(),preserve,true,b,started);
            var proofs=new OrderProofs<String>(null,b)) {
            search.scout(1);
            while(!search.step()) {}
            if (!search.paused()) throw new AssertionError("no resumable state");
            var disposition=search.joinFullSearch(dest,"T",2,stock,seeds,Set.of(),excluded,preserve,true,b,started,proofs);
            boolean transferred=disposition==IntegerCountSearch.Handoff.TRANSFERRED;
            if (transferred) while (!search.step()) {}
            var found=search.result();
            System.out.println(mode+" disposition="+disposition+" adopted="+(proofs.model!=null)+
                    " plan="+(found==null?"-":found.result()+" "+found.seeds())+" work="+b.nodes());
            if (!accept) {
                if (disposition!=IntegerCountSearch.Handoff.DECLINED || proofs.model!=null)
                    throw new AssertionError("different startup scope reused");
            } else {
                if (!transferred || found==null || !found.feasible()) throw new AssertionError("compatible handoff declined");
                PlanVerifier.verify(found);
                PlanVerifier.verifyRuntimeInventory(found);
            }
        }
        if (b.reservedBytes()!=0) throw new AssertionError("leak");
    }

    public static void main(String[] args) {
        for (String mode:args.length==0 ? new String[]{"control","copy","spend","mandatory","mode","excluded","catalog"} : args) run(mode);
    }
}
