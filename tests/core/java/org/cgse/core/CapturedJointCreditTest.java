// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;
import java.util.*;

public final class CapturedJointCreditTest {
    static CapturedRecipe.Input<String> port(int n, String... keys) {
        var parts = new ArrayList<CapturedRecipe.Candidate<String>>();
        for (String key : keys) parts.add(new CapturedRecipe.Candidate<>(new CapturedRecipe.Amount<>(key,n),null,false));
        return new CapturedRecipe.Input<>(1,parts);
    }

    static void check(String name, boolean reverse, boolean ready) {
        var make = new GraphRecipe<>("make#0","make",List.of(new GraphRecipe.Slot<>("A",1)),Map.of("T",1L));
        var word = new GraphPlan<>("T",1,true,new PlanStep.Batch(make.id(),1),Map.of(make.id(),make),
                Map.of("A",1L), Map.of(), Map.of(), GraphPlan.Result.FEASIBLE, 0,0);
        PlanVerifier.verify(word);
        var entries = new ArrayList<CapturedCatalog.Entry<String>>();
        var byOutput = new HashMap<String,List<Integer>>();
        boolean twin = name.startsWith("paired"), collateral = name.equals("collateral");
        var moved = new ArrayList<CapturedRecipe.Amount<String>>();
        moved.add(new CapturedRecipe.Amount<>("B",1));
        if (name.equals("slag") || name.equals("pairedExtra") || name.equals("mixed"))
            moved.add(new CapturedRecipe.Amount<>("waste",37));
        if (twin) moved.add(new CapturedRecipe.Amount<>("C",1));
        if (collateral) moved.add(new CapturedRecipe.Amount<>("A",1));
        if (reverse) Collections.reverse(moved);
        var tools = name.equals("leak") || name.equals("idle") ? port(1,"D","F") : port(1,"ore","dust");
        var move = new CapturedRecipe<>(List.of(port(collateral?2:1,"A"), tools), moved,true,false);
        entries.add(new CapturedCatalog.Entry<>("move","move",move));
        var parts = new ArrayList<>(List.of(port(2,"B")));
        if (name.equals("mixed"))
            parts.set(0,new CapturedRecipe.Input<>(2,port(1,"C","B").candidates(),CapturedRecipe.InputMode.MIXED));
        if (twin) parts.add(port(2,"C"));
        if (name.equals("paid")) parts.add(port(1,"A"));
        var products = new ArrayList<>(List.of(new CapturedRecipe.Amount<>("A",4)));
        if (name.equals("idle")) {
            // The growth also emits waste and has an unused upstream route.
            // Neither D nor waste can pay for B in the growth slots.
            products.add(new CapturedRecipe.Amount<>("waste",1));
            parts.add(port(1,"ore","dust"));
            entries.add(new CapturedCatalog.Entry<>("idle","idle",new CapturedRecipe<>(
                    List.of(port(1, "A")),List.of(new CapturedRecipe.Amount<>("waste",1),
                    new CapturedRecipe.Amount<>("D",1)),true,false)));
        }
        var grow = new CapturedRecipe<>(parts,products,true,false);
        entries.add(new CapturedCatalog.Entry<>("grow","grow",grow));
        if (name.equals("mixed") || name.equals("donor"))
            entries.add(new CapturedCatalog.Entry<>("second","second",new CapturedRecipe<>(
                List.of(port(1,name.equals("mixed")?"A":"water")),List.of(new CapturedRecipe.Amount<>(name.equals("mixed")?"C":"B",1)),true,false)));
        if (reverse) Collections.reverse(entries);
        for (int i=0;i<entries.size();i++) for (var out : entries.get(i).recipe().outputs())
            byOutput.computeIfAbsent(out.what(),k -> new ArrayList<>()).add(i);
        // Every B (or B+C) conversion costs one A. The growth needs two
        // tokens at once. The collateral variant pays 2A before returning
        // 1A. Holding the third token is necessary for its second firing.
        int haveB = name.equals("holding")?1:0;
        int lot = 2+(collateral || name.equals("paid") ? 1 : 0);
        var stock = new LinkedHashMap<>(Map.of("A",lot+(ready?1L:0)-haveB,"ore",4L,"D",4L,"water",4L));
        if (haveB > 0) stock.put("B",(long)haveB);
        var b = new PlanningBudget(0,100_000,100_000,8192,32L<<20,()->false,System::nanoTime,true);
        if (name.equals("before")) b.charge(50_000);
        try (var verify = new CapturedStartupVerification<>(entries,byOutput,word,stock,Set.of(),b,false)) {
            if (name.equals("clock")) {
                if (verify.step()) throw new AssertionError("did not reach suspension");
                b.charge(50_000);
            }
            while (!verify.step()) {}
            if (verify.accepted()!=(ready||name.equals("donor")))
                throw new AssertionError("mode="+name+" ready="+ready+" reversed="+reverse+" accepted="+verify.accepted()+" "+verify.reason());
        }
        if (b.reservedBytes()!=0) throw new AssertionError("memory leaked");
    }

    public static void main(String[] args) {
        for (String name : args.length==0 ? new String[]{"debit","leak","slag","paired","pairedExtra","paid","donor","holding","collateral","mixed","clock","before","idle"}:args)
            for (boolean reverse : List.of(false,true))
                for (boolean ready : List.of(true,false)) check(name,reverse,ready);
    }
}
