// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;

/** Each positive control has a literal, checked word. External keys can be
 * deposited before the first push, but only recipe delta pays the forced T. */
public final class ExternalCoverageTest {
    static GraphRecipe<String> row(String name,String in,String out) {
        var slots=new ArrayList<GraphRecipe.Slot<String>>();
        var product=new LinkedHashMap<String,Long>();
        for(int i=0;i<in.length();i++) slots.add(new GraphRecipe.Slot<>(in.substring(i,i+1),1L));
        for(int i=0;i<out.length();i++) product.merge(out.substring(i,i+1),1L,Long::sum);
        return new GraphRecipe<>(name,name,slots,product);
    }
    static void independent(GraphCompiler<String> c,Map<String,Long> stock,Map<String,Long> emissions,
                            Map<String,Long> seeds,String word) {
        var balance=new HashMap<>(stock);
        emissions.forEach((k,n)->balance.merge(k,n,Long::sum));
        long opening=balance.getOrDefault("T",0L);
        for(String step:word.split(" ")) {
            var r=c.catalog().stream().filter(f->f.id().equals(step)).findFirst().orElseThrow();
            for(var slot:r.slots()) if(balance.merge(slot.key(),-slot.amount(),Long::sum)<0)
                throw new AssertionError("witness lacks "+slot);
            r.outputs().forEach((k,n)->balance.merge(k,n,Long::sum));
        }
        if (balance.getOrDefault("T",0L)-opening<2) throw new AssertionError("not manufactured");
        balance.merge("T",-2L,Long::sum);
        seeds.forEach((k,n)->{if(balance.getOrDefault(k,0L)<n) throw new AssertionError("unmet "+k);});
    }
    static PlanningBudget budget(boolean next) {
        return new PlanningBudget(0,2_000_000,2_000_000,8192,32L<<20,()->false,System::nanoTime,next);
    }
    static void positive(String label,GraphCompiler<String> c,Map<String,Long> stock,Map<String,Long> emissions,
                         Map<String,Long> seeds,String word,boolean next,boolean preserve) {
        independent(c,stock,emissions,seeds,word);
        var b=budget(next);
        var w=new GraphPlanningWork<>(c,"T",2,stock,emissions.keySet(),seeds,preserve,true,b);
        try {
            while(!w.step()) {}
            var p=w.result();
            if (w.originalProofComplete() || p.result()==GraphPlan.Result.INFEASIBLE)
                throw new AssertionError("false global negative "+label);
            if (!p.feasible()) throw new AssertionError("missed explicit execution "+word);
            PlanVerifier.verify(p);
            seeds.forEach((k,n)->{if(p.seeds().getOrDefault(k,0L)<n) throw new AssertionError("unrecorded seed "+k);});
            for(var e:p.initial().entrySet()) if(!emissions.containsKey(e.getKey()) && stock.getOrDefault(e.getKey(),0L)<e.getValue())
                throw new AssertionError("unfunded "+e);
            long net=0;
            for(var e:p.patternTimes().entrySet()) {
                var r=p.recipes().get(e.getKey());
                net+=e.getValue()*(r.outputs().getOrDefault("T",0L)-r.inputs().getOrDefault("T",0L));
            }
            if (net<2) throw new AssertionError("emission replaced manufacture "+label);
        } finally {
            w.close();
            if(b.reservedBytes()!=0 || c.cacheMetrics().activeSearches()!=0) throw new AssertionError("leak "+label);
        }
    }
    static void run(String branch,boolean next,boolean preserve) {
        var make=row("m","R","T");
        var feed=row("f","R","X");
        var bad=row("z","Z","X");
        var use=row("u","X","T");
        switch(branch) {
            case "seed","held","nonTargetSeed" -> {
                var c=new GraphCompiler<>(List.of(make,feed));
                var inv=branch.equals("held")?Map.of("R",2L,"T",1L):Map.of("R",2L);
                String key=branch.equals("nonTargetSeed")?"X":"T";
                positive(branch,c,inv,Map.of(key,1L),Map.of(key,1L),"m m",next,preserve);
            }
            case "co" -> {
                var c=new GraphCompiler<>(List.of(bad,row("b","R","XA"),row("u","AX","T")));
                positive(branch,c,Map.of("R",2L),Map.of("X",2L),Map.of(),"b u b u",next,preserve);
            }
            case "seedCo" -> {
                var c=new GraphCompiler<>(List.of(bad,row("b","R","XE"),use));
                positive(branch,c,Map.of("R",1L),Map.of("X",1L),Map.of("E",1L),"b u u",next,preserve);
            }
            case "scc" -> {
                var c=new GraphCompiler<>(List.of(bad,row("b","X","A"),row("v","A","XT")));
                positive(branch,c,Map.of(),Map.of("X",1L),Map.of(),"b v b v",next,preserve);
            }
            case "switch" -> {
                var c=new GraphCompiler<>(List.of(bad,feed,use));
                positive("on",c,Map.of(),Map.of("X",2L),Map.of(),"u u",next,preserve);
                if (c.cached("T",Map.of(),Set.of())!=null)
                    throw new AssertionError("external leaf leaked into uncut key");
                var full=c.compile("T",Map.of(),Set.of(),budget(next));
                if (full.selected().get("X")!=bad) throw new AssertionError("wrong public compile root");
                positive("off1",c,Map.of("Z",2L),Map.of(),Map.of(),"z u z u",next,preserve);
                positive("off2",c,Map.of("R",2L),Map.of(),Map.of(),"f u f u",next,preserve);
                positive("on2",c,Map.of(),Map.of("X",2L),Map.of(),"u u",next,preserve);
            }
            default -> throw new IllegalArgumentException(branch);
        }
    }
    public static void main(String[] args) {
        if (args.length == 0) {
            for (var mode : "seed held nonTargetSeed co seedCo scc switch".split(" ")) {
                main(new String[]{mode, "next"});
                main(new String[]{mode, "legacy"});
            }
            return;
        }
        String branch=args.length>0?args[0]:"seed";
        boolean next=args.length<2 || !args[1].equals("legacy");
        run(branch,next,false);
        run(branch,next,true);
    }
}
