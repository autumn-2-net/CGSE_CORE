// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.nio.file.*;
import java.util.*;

/** Exact synthetic appendix inputs; reference ordering is never solver input. */
public final class CountPeriodPipelineTest {
    static final long WORK=60_000_000;
    record Fixture(List<GraphRecipe<String>> recipes, Map<String,Long> stock, Map<String,BigInteger> counts) {}
    public static void main(String[] args) throws Exception {
        var options=Arrays.asList(args); boolean observe=options.contains("observe");
        var names=new ArrayList<String>();
        for(String a:args) if(!Set.of("observe","fixed","full").contains(a)) names.add(a);
        if(names.isEmpty()) names.addAll(List.of("ratio-16","ratio-tight-16","ratio-64","ratio-tight-64"));
        for(String name:names) {
            Fixture f=read(name);
            if(!options.contains("full")) run(name,f,false,observe);
            if(!options.contains("fixed")) run(name,f,true,observe);
        }
    }
    static Fixture read(String name) throws Exception {
        try(var s=new Scanner(Files.readString(Path.of("tests/core/data/cyclic-period",name+".txt")))) {
            int n=s.nextInt(),period=s.nextInt(),repeats=s.nextInt();
            var stock=new LinkedHashMap<String,Long>();for(int i=0;i<n;i++)stock.put("x"+i,s.nextLong());
            var recipes=new ArrayList<GraphRecipe<String>>();var counts=new LinkedHashMap<String,BigInteger>();
            for(int i=0;i<n;i++) {
                var in=new LinkedHashMap<String,Long>();in.put("x"+s.nextInt(),s.nextLong());in.put("x"+s.nextInt(),s.nextLong());
                recipes.add(recipe("r"+i,in,Map.of("x"+i,s.nextLong())));counts.put("r"+i,s.nextBigInteger());
            }
            var in=new LinkedHashMap<String,Long>();for(int i=0;i<n;i++)in.put("x"+i,s.nextLong());
            recipes.add(recipe("finish",in,Map.of("target",1L)));counts.put("finish",BigInteger.ONE);
            check(!s.hasNext(),"Trailing fixture data");
            check(counts.values().stream().reduce(BigInteger.ZERO,BigInteger::add).equals(BigInteger.valueOf((long)period*repeats+1)),"Fixture counts");
            return new Fixture(recipes,stock,counts);
        }
    }
    static GraphRecipe<String> recipe(String id,Map<String,Long> in,Map<String,Long> out) {
        return new GraphRecipe<>(id,id,in.entrySet().stream().map(e->new GraphRecipe.Slot<>(e.getKey(),e.getValue())).toList(),out);
    }
    static void run(String name,Fixture f,boolean full,boolean observe) {
        var b=new PlanningBudget(0,WORK,256L<<20,()->false,System::nanoTime);b.enableMetrics();
        long start=System.nanoTime();PlanStep witness=null;String result="LIMIT";
        if(full) {
            var p=new GraphPlanner<>(new GraphCompiler<>(f.recipes)).plan("target",1,f.stock,false,true,b);
            if(p!=null) result=String.valueOf(p.status());
            if(p!=null && p.status().executable() && p.missingExact().isEmpty()) {
                PlanVerifier.verify(p);check(p.missingExact().isEmpty(),"Missing stock");
                p.initialExact().forEach((k,v)->check(v.compareTo(BigInteger.valueOf(f.stock.getOrDefault(k,0L)))<=0,"Invented stock"));
                var initial=new LinkedHashMap<String,Long>();p.initialExact().forEach((k,v)->initial.put(k,v.longValueExact()));
                witness=p.steps();verify(f,witness,initial,p.patternTimesExact(),false);
            }
        } else try(var model=RecipeCountModel.forShell(f.recipes,Map.of("target",BigInteger.ONE),f.stock,Set.of(),b)) {
            var counts=model.recipes.stream().map(r->f.counts.get(r.id())).toArray(BigInteger[]::new);
            try(var schedule=new CountSchedule<>(model,counts,b)) {
                try {while(!schedule.step()){} result=String.valueOf(schedule.result());witness=schedule.witness();}
                catch(PlanningBudget.Exhausted limit) { /* No negative oracle from a resource limit. */ }
                if(witness!=null)verify(f,witness,f.stock,f.counts,!observe);
            }
        }
        check(b.reservedBytes()==0,"Ownership leaked");
        System.out.println("PERIOD "+(full?"FULL":"fixed")+" "+name+" result="+result+" work="+b.nodes()+" search_work="+b.searchWork()+" nanos="+(System.nanoTime()-start)+" diagnostics="+b.diagnostics());
        System.out.println("PERIOD costs "+name+" "+b.pipelineMetrics());
        if(!observe)check(witness!=null,"No witness: "+name);
    }
    static void verify(Fixture f,PlanStep step,Map<String,Long> initial,Map<String,BigInteger> expected,boolean requireRepeat) {
        var held=new LinkedHashMap<String,BigInteger>();initial.forEach((k,v)->held.put(k,BigInteger.valueOf(v)));
        var recipes=new LinkedHashMap<String,GraphRecipe<String>>();f.recipes.forEach(r->recipes.put(r.id(),r));
        var counts=new LinkedHashMap<String,BigInteger>();boolean[] repeat={false};replay(step,recipes,held,counts,repeat);
        expected.forEach((id,c)->check(counts.getOrDefault(id,BigInteger.ZERO).equals(c),"Count mismatch "+id));
        counts.forEach((id,c)->check(expected.getOrDefault(id,BigInteger.ZERO).equals(c),"Unexpected recipe "+id));
        check(held.getOrDefault("target",BigInteger.ZERO).compareTo(BigInteger.ONE)>=0,"Target missing");
        if(requireRepeat)check(repeat[0],"No reusable Repeat");
    }
    static void replay(PlanStep step,Map<String,GraphRecipe<String>> recipes,Map<String,BigInteger> held,Map<String,BigInteger> counts,boolean[] repeat) {
        if(step instanceof PlanStep.Batch batch) {
            var r=Objects.requireNonNull(recipes.get(batch.recipe()));
            for(long i=0;i<batch.runs();i++) {
                r.inputs().forEach((k,v)->check(held.getOrDefault(k,BigInteger.ZERO).compareTo(BigInteger.valueOf(v))>=0,"Unfunded primitive input "+r.id()+"/"+k));
                r.inputs().forEach((k,v)->held.merge(k,BigInteger.valueOf(v).negate(),BigInteger::add));
                r.outputs().forEach((k,v)->held.merge(k,BigInteger.valueOf(v),BigInteger::add));counts.merge(r.id(),BigInteger.ONE,BigInteger::add);
            }
        } else if(step instanceof PlanStep.Repeat r) {
            repeat[0]|=r.times()>1;for(long i=0;i<r.times();i++)replay(r.body(),recipes,held,counts,repeat);
        } else for(var child:((PlanStep.Sequence)step).children())replay(child,recipes,held,counts,repeat);
    }
    static void check(boolean ok,String message) {if(!ok)throw new AssertionError(message);}
}
