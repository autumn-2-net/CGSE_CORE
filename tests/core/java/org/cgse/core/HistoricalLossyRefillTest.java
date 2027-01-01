// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import org.cgse.core.*;

public final class HistoricalLossyRefillTest {
    static int checks;
    static CatalystPolicy policy;
    static GraphRecipe<String> recipe(String id, Map<String,Long> in, Map<String,Long> out) {
        return new GraphRecipe<>(id,id,in.entrySet().stream().map(e -> new GraphRecipe.Slot<>(e.getKey(),e.getValue())).toList(),out);
    }
    static GraphPlan<String> solve(String material,long n,Map<String,Long> stock,boolean preserve) {
        var recipes=List.of(recipe("compress",Map.of("dust",4L),Map.of("gem",3L)),
                recipe("grind",Map.of("gem",1L),Map.of("dust",1L)),
                recipe("finish",Map.of(material,1L),Map.of("P",1L)));
        var b=new PlanningBudget(0,4_000_000,128L<<20,()->false,System::nanoTime);
        var w=new GraphPlanningWork<>(new GraphCompiler<>(recipes),"P",n,stock,preserve,true,b).catalysts(policy);
        GraphPlan<String> p;
        try {
            while (!w.step()) {}
            p = w.result();
        } finally { w.close(); }
        check(b.reservedBytes() == 0, "Conversion leaked workspace");
        if(p.status().executable())PlanVerifier.verify(p);
        else {
            if(p.missingExact().isEmpty())throw new AssertionError("No missing preview: "+p.status()+" "+b.diagnostics());
            PlanVerifier.verify(new GraphPlan<>(p.target(),p.amount(),p.preserveSeeds(),p.steps(),p.recipes(),p.initialExact(),p.seeds(),Map.of(),PlanningStatus.funded(),0,0));
        }
        System.out.println("CONVERSION "+material+" n="+n+" stock="+stock+" result="+p.status()+" times="+p.patternTimesExact()+" initial="+p.initialExact()+" missing="+p.missingExact());
        return p;
    }
    static void check(boolean value,String message){checks++;if(!value)throw new AssertionError(message);}
    public static void main(String[]args) {
        for(CatalystPolicy next:List.of(CatalystPolicy.MINIMAL,CatalystPolicy.STOCK,new CatalystPolicy(64,64))){policy=next;cases();}
        System.out.println("LOSSY_CONVERSION_PASS "+checks);
    }
    static void cases() {
        var reportedRecipes=List.of(recipe("compress",Map.of("dust",4L),Map.of("gem",3L)),recipe("grind",Map.of("gem",1L),Map.of("dust",1L)));
        for(long order:new long[]{6,Long.MAX_VALUE}) {
            var b=new PlanningBudget(0,4_000_000,128L<<20,()->false,System::nanoTime);
            var w=new GraphPlanningWork<>(new GraphCompiler<>(reportedRecipes),"gem",order,Map.of("gem",1L),true,true,b).catalysts(policy);
            GraphPlan<String> p;
            try {
                while (!w.step()) {}
                p = w.result();
            } finally { w.close(); }
            check(b.reservedBytes() == 0, "Reported case leaked workspace");
            BigInteger expectedRuns=BigInteger.valueOf(order).add(BigInteger.TWO).divide(BigInteger.valueOf(3));
            // Forced delivery means 3*c - g >= order. For any c above
            // ceil(order/3), even grinding the whole surplus costs at
            // least one more dust. At the minimum c, at most one held
            // gem is available to grind before the first compression.
            var surplus = expectedRuns.multiply(BigInteger.valueOf(3)).subtract(BigInteger.valueOf(order));
            var ground = surplus.min(BigInteger.ONE);
            var dust = expectedRuns.multiply(BigInteger.valueOf(4)).subtract(ground);
            check(expectedRuns.equals(p.patternTimesExact().get("compress")), "Unnecessary compression");
            check(ground.equals(p.patternTimesExact().getOrDefault("grind", BigInteger.ZERO)), "Wrong use of surplus");
            check(p.missingExact().equals(Map.of("dust", dust)), "Not the minimum dust payment");
            check(p.initialExact().getOrDefault("gem", BigInteger.ZERO).signum() == 0,
                    "A prior batch covers the surplus conversion without borrowing");
            check(p.initialExact().get("dust").equals(dust), "Wrong dust reservation");
            check(p.netProductionVerified(), "Force credit not checked");
            PlanVerifier.verify(new GraphPlan<>(p.target(),p.amount(),p.preserveSeeds(),p.steps(),p.recipes(),p.initialExact(),p.seeds(),Map.of(),PlanningStatus.funded(),0,0));
            System.out.println("REPORTED n="+order+" times="+p.patternTimesExact()+" missing="+p.missingExact());
        }
        for(String material:List.of("gem","dust"))for(long n:new long[]{1,10,1_000_000,Integer.MAX_VALUE,Long.MAX_VALUE}) {
            BigInteger runs=material.equals("gem")?BigInteger.valueOf(n).add(BigInteger.TWO).divide(BigInteger.valueOf(3)):BigInteger.valueOf(n);
            BigInteger raw=runs.multiply(BigInteger.valueOf(material.equals("gem")?4:1));
            String source=material.equals("gem")?"dust":"gem", used=material.equals("gem")?"compress":"grind", unused=material.equals("gem")?"grind":"compress";
            for(boolean funded:new boolean[]{false,true}) {
                if(funded&&raw.bitLength()>63)continue;
                var p=solve(material,n,funded?Map.of(source,raw.longValueExact()):Map.of(),true);
                check(p.status().executable()==funded,"Wrong funding result");
                BigInteger reverse=p.patternTimesExact().getOrDefault(unused,BigInteger.ZERO);
                check(material.equals("gem")?reverse.compareTo(BigInteger.valueOf(3))<0:reverse.signum()==0,"Avoidable full round trip "+unused);
                if(reverse.signum()==0){
                    check(runs.equals(p.patternTimesExact().get(used)),"Wrong direct count");
                    check(p.initialExact().equals(Map.of(source,raw)),"Unnecessary conversion inventory");
                    check(funded||p.missingExact().equals(Map.of(source,raw)),"Incorrect exact shortage");
                } else check(p.initialExact().getOrDefault(source,BigInteger.ZERO).compareTo(raw)<=0,"Mixed conversion did not save input");
            }
        }
        var topup=solve("gem",2,Map.of("gem",1L,"dust",3L),false);
        check(topup.status().executable(),"Lost legitimate batch top-up");
        check(topup.patternTimesExact().containsKey("compress")&&topup.patternTimesExact().containsKey("grind"),"Expected necessary mixed conversion");
        // No gems are held. Two spare gems from the first compression
        // can be ground before the last one. Each additional compression
        // would cost four dust and return at most three.
        for (long n : new long[] {10, Long.MAX_VALUE}) {
            var p = solve("gem", n, Map.of("dust", 4L), true);
            var runs = BigInteger.valueOf(n).add(BigInteger.TWO).divide(BigInteger.valueOf(3));
            var dust = runs.multiply(BigInteger.valueOf(4)).subtract(BigInteger.TWO);
            check(p.missingExact().equals(Map.of("dust", dust.subtract(BigInteger.valueOf(4)))),
                    "Did not reuse the full batch surplus " + p.missingExact());
            check(p.initialExact().equals(Map.of("dust", dust)), "Borrowed gems to recover the surplus");
        }
    }
}
