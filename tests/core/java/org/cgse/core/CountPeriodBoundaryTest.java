// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;

/** Cheap physical-boundary checks shared by all fixed-count scheduling candidates. */
public final class CountPeriodBoundaryTest {
    public static void main(String[] args) throws Exception {
        gcdOne(); finiteConsumable(); cancellation();
        candidateConsumable(); candidateLimit(); feedback(); candidateCancellation(); hugeRepeat(); configurationSkip();
        densePeriod(256,16,true); densePeriod(32,31,true); densePeriod(32,31,false); externalConsumable(); explicitFinalInventory();
        periodFinalInventory();
        rejectedPeriodWitness();
        System.out.println("Period boundary checks passed");
    }
    static void gcdOne() {
        var recipes=List.of(CountPeriodPipelineTest.recipe("a",Map.of("b",1L),Map.of("a",2L)),
                CountPeriodPipelineTest.recipe("b",Map.of("a",1L),Map.of("b",1L)));
        var stock=Map.of("b",1L);var counts=Map.of("a",BigInteger.ONE,"b",BigInteger.ONE);
        var b=budget(()->false);
        try(var model=RecipeCountModel.forShell(recipes,Map.of("a",BigInteger.ONE),stock,Set.of(),b);
            var work=new CountSchedule<>(model,new BigInteger[]{BigInteger.ONE,BigInteger.ONE},b)) {
            while(!work.step()){}
            check(work.result()==CountSchedule.Result.WITNESS,"gcd1 ordinary schedule lost");
            replay(work.witness(),recipes,stock,counts);
            check(exactCounts(work.witness(),BigInteger.ONE).equals(counts),"gcd1 schedule changed a unit count");
        }
        check(b.reservedBytes()==0,"gcd1 leaked");
    }
    static List<GraphRecipe<String>> consumableRecipes() {
        return List.of(CountPeriodPipelineTest.recipe("a",Map.of("b",1L,"raw",1L),Map.of("a",2L)),
                CountPeriodPipelineTest.recipe("b",Map.of("a",1L),Map.of("b",1L)));
    }
    static void finiteConsumable() {
        // The primitive first period is funded. All32 periods are not: raw has negative delta.
        var recipes=consumableRecipes();var stock=Map.of("b",1L,"raw",1L);
        var held=new LinkedHashMap<String,BigInteger>();stock.forEach((k,v)->held.put(k,BigInteger.valueOf(v)));
        var byId=new LinkedHashMap<String,GraphRecipe<String>>();recipes.forEach(r->byId.put(r.id(),r));
        CountPeriodPipelineTest.replay(new PlanStep.Sequence(List.of(new PlanStep.Batch("a",1),new PlanStep.Batch("b",1))),byId,held,new LinkedHashMap<>(),new boolean[1]);
        var b=budget(()->false);
        try(var model=RecipeCountModel.forShell(recipes,Map.of("a",BigInteger.valueOf(32)),stock,Set.of(),b);
            var work=new CountSchedule<>(model,new BigInteger[]{BigInteger.valueOf(32),BigInteger.valueOf(32)},b)) {
            try {while(!work.step()){}}catch(PlanningBudget.Exhausted limit){}
            check(work.witness()==null && work.result()!=CountSchedule.Result.WITNESS,"First-round-only consumable accepted as repeat");
        }
        check(b.reservedBytes()==0,"Finite consumable leaked");
    }
    static void cancellation() {
        var cancelled=new AtomicBoolean();var b=budget(cancelled::get);var recipes=consumableRecipes();
        try(var model=RecipeCountModel.forShell(recipes,Map.of("a",BigInteger.valueOf(32)),Map.of("b",1L,"raw",32L),Set.of(),b);
            var work=new CountSchedule<>(model,new BigInteger[]{BigInteger.valueOf(32),BigInteger.valueOf(32)},b)) {
            cancelled.set(true);
            try {work.step();throw new AssertionError("Cancellation ignored");}catch(CancellationException expected){}
        }
        check(b.reservedBytes()==0,"Cancellation leaked");
    }
    static void candidateConsumable() {
        var b=budget(()->false);var recipes=consumableRecipes();
        try(var model=RecipeCountModel.forShell(recipes,Map.of("a",BigInteger.valueOf(32)),Map.of("b",1L,"raw",1L),Set.of(),b);
            var work=new CountPeriodSchedule<>(model,new BigInteger[]{BigInteger.valueOf(32),BigInteger.valueOf(32)},b)) {
            while(!work.step()){}
            check(work.witness()==null,"Period candidate accepted finite consumable");
            check(work.reason().equals("complete_repeat_unfunded"),"Did not verify all repeats: "+work.reason());
        }
        check(b.reservedBytes()==0,"Direct consumable leaked");
    }
    static void candidateLimit() throws Exception {
        for (boolean component : List.of(false, true)) {
            var f=CountPeriodPipelineTest.read(component ? "ratio-tight-128" : "ratio-16");
            long cap=component ? 24_000 : 64_000;
            for (boolean interrupt : List.of(false, true)) {
                var b=new PlanningBudget(0,cap,64L<<20,()->false,System::nanoTime);
                try(var model=RecipeCountModel.forShell(f.recipes(),Map.of("target",BigInteger.ONE),f.stock(),Set.of(),b)) {
                    long owner=b.reservedBytes(), start=b.searchWork();
                    try(var work=new CountPeriodSchedule<>(model,model.recipes.stream().map(r->f.counts().get(r.id())).toArray(BigInteger[]::new),b,component)) {
                        try {
                            while(!work.step()){}
                            check(!interrupt && work.witness()!=null,"Unexpected period completion: "+work.reason());
                            CountPeriodPipelineTest.verify(f,work.witness(),f.stock(),f.counts(),true);
                            check(b.remainingWork()>0,"Affordable period exhausted budget");
                            cap=start+(b.searchWork()-start)/2;
                        } catch (PlanningBudget.Exhausted ex) {
                            if (!interrupt || ex.limit()!=PlanningStatus.Stop.SEARCH_LIMIT) throw ex;
                            check(work.witness()==null && work.fold()==null,"Published unchecked period at cutoff");
                        }
                    }
                    check(b.reservedBytes()==owner,"Candidate workspace leaked into owner");
                }
                check(b.reservedBytes()==0,"Candidate model leaked");
            }
        }
    }
    static void feedback() {
        for (long yield : new long[]{1,2}) {
            var a=CountPeriodPipelineTest.recipe("a",Map.of("B",1L),Map.of("A",yield));
            var b=CountPeriodPipelineTest.recipe("b",Map.of("A",1L),Map.of("B",1L));
            var stock=Map.of("B",1L);
            var budget=new PlanningBudget(0,24_000,64L<<20,()->false,System::nanoTime);
            try(var trial=new UniqueRegionPeriod<>(List.of(a,b),Map.of("a",a,"b",b),
                    Map.of("A",BigInteger.valueOf(64)),stock,Set.of(),"A",64,false,false,budget)) {
                while(!trial.step()){}
                var choice=trial.result();
                if (yield==1) check(choice==null,"Conserved token was duplicated");
                else {
                    check(choice!=null && choice.runs().equals(BigInteger.ONE),"Productive loop abandoned");
                    replay(choice.body(),List.of(a,b),stock,Map.of("a",BigInteger.valueOf(63),"b",BigInteger.valueOf(62)));
                }
            }
            check(budget.reservedBytes()==0,"Feedback detection leaked");
        }
    }
    static void candidateCancellation() throws Exception {
        for (boolean skipWindow : List.of(false, true)) {
            var f=CountPeriodPipelineTest.read(skipWindow ? "ratio-tight-128" : "ratio-16");var cancelled=new AtomicBoolean();var b=budget(cancelled::get);
            try(var model=RecipeCountModel.forShell(f.recipes(),Map.of("target",BigInteger.ONE),f.stock(),Set.of(),b)) {
                long owner=b.reservedBytes();
                try(var work=new CountPeriodSchedule<>(model,model.recipes.stream().map(r->f.counts().get(r.id())).toArray(BigInteger[]::new),b,skipWindow)) {
                    long mark = b.nodes();
                    do {
                        check(!work.step(),"Cancellation fixture finished too early");
                    } while (b.nodes() - mark < (skipWindow ? 200 : f.recipes().size()));
                    check(b.reservedBytes()>owner,"No live candidate workspace");cancelled.set(true);
                    try {work.step();throw new AssertionError("Midsearch cancellation ignored");}catch(CancellationException expected){}
                }
                check(b.reservedBytes()==owner,"Midsearch cancellation leaked into owner");
            }
            check(b.reservedBytes()==0,"Midsearch cancellation model leaked");
        }
    }
    static void hugeRepeat() {
        var recipes=List.of(CountPeriodPipelineTest.recipe("a",Map.of("b",1L),Map.of("a",1L)),
                CountPeriodPipelineTest.recipe("b",Map.of("a",1L),Map.of("b",1L)));
        var b=budget(()->false);var n=BigInteger.TEN.pow(30);
        try(var model=RecipeCountModel.forShell(recipes,Map.of("b",BigInteger.ONE),Map.of("b",1L),Set.of(),b);
            var work=new CountPeriodSchedule<>(model,new BigInteger[]{n,n},b)) {
            while(!work.step()){}
            check(work.witness()!=null,"Huge exact repeat rejected: "+work.reason());
            var byId=new LinkedHashMap<String,GraphRecipe<String>>();recipes.forEach(r->byId.put(r.id(),r));
            var summary=PrimitivePlanOracle.summary(work.witness(),byId,new IdentityHashMap<>());
            summary.need().forEach((k,v)->check(v.compareTo(k.equals("b")?BigInteger.ONE:BigInteger.ZERO)<=0,"Huge repeat unfunded"));
            check(summary.delta().values().stream().allMatch(v->v.signum()==0),"Huge repeat changed balanced inventory");
            check(exactCounts(work.witness(),BigInteger.ONE).equals(Map.of("a",n,"b",n)),"Huge repeat count truncated");
        }
        check(b.reservedBytes()==0,"Huge repeat leaked");
    }
    static void configurationSkip() {
        var recipes=List.of(new GraphRecipe<>("a","a",List.of(new GraphRecipe.Slot<>("b",1),
                        new GraphRecipe.Slot<>("tool",1,0,true,true)),Map.of("a",1L,"tool",1L)),
                CountPeriodPipelineTest.recipe("b",Map.of("a",1L),Map.of("b",1L)));
        var b=budget(()->false);
        try(var model=RecipeCountModel.forShell(recipes,Map.of("b",BigInteger.ONE),Map.of("b",1L,"tool",1L),Set.of(),b)) {
            long owner=b.reservedBytes();
            try(var work=new CountPeriodSchedule<>(model,new BigInteger[]{BigInteger.valueOf(32),BigInteger.valueOf(32)},b)) {
                check(work.step() && work.witness()==null,"Configuration semantics entered period search");
                check(b.reservedBytes()==owner,"Unsupported semantics reserved candidate storage");
            }
        }
        check(b.reservedBytes()==0,"Configuration skip leaked");
    }
    static void rejectedPeriodWitness() throws Exception {
        var f=CountPeriodPipelineTest.read("ratio-16");
        var b=new PlanningBudget(0,60_000_000,256L<<20,()->false,System::nanoTime);
        try(var model=RecipeCountModel.forShell(f.recipes(),Map.of("target",BigInteger.ONE),f.stock(),Set.of(),b)) {
            var vector=model.recipes.stream().map(r->f.counts().get(r.id())).toArray(BigInteger[]::new);
            try(var work=new CountSchedule<>(model,vector,b).retainWitnessForAssembly()) {
                while(!work.step()){}
                check(work.result()==CountSchedule.Result.WITNESS,"No period witness to reject");
                var first=work.witness();
                CountPeriodPipelineTest.verify(f,first,f.stock(),f.counts(),true);
                long before=b.nodes();
                check(work.retryAfterRejectedWitness(),"Rejected period discarded same-count continuation");
                while(!work.step()){}
                check(b.nodes()>before,"Rejected witness did not resume scheduling");
                check(work.result()==CountSchedule.Result.WITNESS && !first.equals(work.witness()),
                        "Lost the other executable order for the same counts");
                CountPeriodPipelineTest.verify(f,work.witness(),f.stock(),f.counts(),true);
            }
        }
        check(b.reservedBytes()==0,"Rejected period leaked");
    }
    static void densePeriod(int n,int inputs,boolean funded) {
        // Every recipe depends on its predecessor. Verify the full component
        // across both high port counts and densely shared scoring updates.
        var recipes=new ArrayList<GraphRecipe<String>>();var stock=new LinkedHashMap<String,Long>();
        var counts=new BigInteger[n];Arrays.fill(counts,BigInteger.valueOf(32));
        for(int i=0;i<n;i++) {
            var in=new LinkedHashMap<String,Long>();
            for(int k=1;k<=inputs;k++)in.put("d"+Math.floorMod(i-k,n),1L);
            recipes.add(CountPeriodPipelineTest.recipe("d"+i,in,Map.of("d"+i,(long)inputs)));
            if(funded) stock.put("d"+i,100L);
        }
        var b=budget(()->false);
        try(var model=RecipeCountModel.forShell(recipes,Map.of("d0",BigInteger.ONE),stock,Set.of(),b)) {
            long owner=b.reservedBytes(),before=b.nodes();
            for (boolean skipWindow : List.of(false, true))
            try(var work=new CountPeriodSchedule<>(model,counts,b,skipWindow)) {
                int steps=0;while(!work.step())check(++steps<10_000,"Dense admission did not remain bounded");
                if (!funded)
                    check(work.witness()==null,"Ineligible dense candidate accepted");
                else check(work.witness()!=null,"Lost verified dense period: "+work.reason());
                if (work.witness()!=null) {
                    var expected=new LinkedHashMap<String,BigInteger>();
                    for(var r:recipes) expected.put(r.id(),BigInteger.valueOf(32));
                    replay(work.witness(),recipes,stock,expected);
                }
                check(b.remainingWork()>500_000 && b.nodes()-before<200_000,"Dense period exhausted parent scheduling budget");
            }
            check(b.reservedBytes()==owner,"Dense candidate leaked reserved workspace");
        }
        check(b.reservedBytes()==0,"Dense model leaked");
    }
    static void externalConsumable() {
        var recipes=consumableRecipes();var b=budget(()->false);var n=BigInteger.valueOf(32);
        try(var model=RecipeCountModel.forShell(recipes,Map.of("a",n),Map.of("b",1L),Set.of("raw"),b);
            var work=new CountPeriodSchedule<>(model,new BigInteger[]{n,n},b)) {
            while(!work.step()){}
            check(work.witness()!=null,"Unlimited external input was treated as finite: "+work.reason());
            // The oracle explicitly funds the32 externally supplied units;
            // no such stock was supplied to the solver's finite inventory.
            replay(work.witness(),recipes,Map.of("b",1L,"raw",32L),Map.of("a",n,"b",n));
        }
        check(b.reservedBytes()==0,"External input leaked");
    }
    static void explicitFinalInventory() {
        // Existing target stock already covers delivery. force=true must still
        // manufacture a positive gain while retaining the explicit b seed.
        var recipes=consumableRecipes();var stock=Map.of("a",32L,"b",1L,"raw",32L);var b=budget(()->false);
        var work=new GraphPlanningWork<>(new GraphCompiler<>(recipes),"a",32,stock,Set.of(),Map.of("b",1L),false,true,b,GraphMode.FULL);
        try {
            while(!work.step()){}
            var p=work.result();check(p!=null && p.status().executable() && p.missingExact().isEmpty(),"Explicit final inventory FULL request failed");
            PlanVerifier.verify(p);check(p.seeds().getOrDefault("b",0L)>=1,"Explicit final requirement dropped");
            p.initialExact().forEach((k,v)->check(v.compareTo(BigInteger.valueOf(stock.getOrDefault(k,0L)))<=0,"Forced request invented stock"));
            var held=new LinkedHashMap<String,BigInteger>();p.initialExact().forEach(held::put);
            CountPeriodPipelineTest.replay(p.steps(),p.recipes(),held,new LinkedHashMap<>(),new boolean[1]);
            check(held.getOrDefault("b",BigInteger.ZERO).compareTo(BigInteger.ONE)>=0,"Explicit final inventory consumed");
            check(held.getOrDefault("a",BigInteger.ZERO).compareTo(BigInteger.valueOf(32))>=0,"Forced production target missing");
            check(p.patternTimesExact().getOrDefault("a",BigInteger.ZERO).signum()>0,"Forced manufacture bypassed");
            var summary=PrimitivePlanOracle.summary(p.steps(),p.recipes(),new IdentityHashMap<>());
            check(summary.delta().getOrDefault("a",BigInteger.ZERO).signum()>0,"Forced production returned neutral turnover");
        } finally {work.close();}
        check(b.reservedBytes()==0,"Explicit final FULL request leaked");
    }
    static void periodFinalInventory() throws Exception {
        var f=CountPeriodPipelineTest.read("ratio-16");var stock=new LinkedHashMap<>(f.stock());
        stock.merge("x0",1L,Long::sum);
        // Exercise the repeat directly, independently of which mainline candidate wins.
        var fixed=budget(()->false);
        try(var model=RecipeCountModel.forShell(f.recipes(),Map.of("target",BigInteger.ONE,"x0",BigInteger.ONE),stock,Set.of(),fixed);
            var period=new CountPeriodSchedule<>(model,model.recipes.stream().map(r->f.counts().get(r.id())).toArray(BigInteger[]::new),fixed)) {
            while(!period.step()){}
            check(period.witness()!=null,"No funded period with final reserve");
            var held=new LinkedHashMap<String,BigInteger>();
            stock.forEach((key,value)->held.put(key,BigInteger.valueOf(value)));
            var byId=new LinkedHashMap<String,GraphRecipe<String>>();
            f.recipes().forEach(r->byId.put(r.id(),r));
            var observed=new LinkedHashMap<String,BigInteger>();boolean[] repeat={false};
            CountPeriodPipelineTest.replay(period.witness(),byId,held,observed,repeat);
            check(repeat[0] && observed.equals(f.counts()),"Incorrect repeated opening");
            check(held.getOrDefault("target",BigInteger.ZERO).signum()>0,"Period did not deliver");
            check(held.getOrDefault("x0",BigInteger.ZERO).signum()>0,"Period consumed final reserve");
        }
        check(fixed.reservedBytes()==0,"Fixed period leaked");
        var b=new PlanningBudget(0,60_000_000,256L<<20,()->false,System::nanoTime);
        var work=new GraphPlanningWork<>(new GraphCompiler<>(f.recipes()),"target",1,stock,Set.of(),Map.of("x0",1L),false,true,b,GraphMode.FULL);
        try {
            while(!work.step()){}
            var p=work.result();check(p!=null && p.status().executable() && p.missingExact().isEmpty(),"Period final reserve request failed");
            PlanVerifier.verify(p);check(p.seeds().getOrDefault("x0",0L)>=1,"Period final reserve dropped");

            var held=new LinkedHashMap<String,BigInteger>();p.initialExact().forEach((k,v)->{
                check(v.compareTo(BigInteger.valueOf(stock.getOrDefault(k,0L)))<=0,"Period reserve invented stock");held.put(k,v);
            });
            CountPeriodPipelineTest.replay(p.steps(),p.recipes(),held,new LinkedHashMap<>(),new boolean[1]);
            check(held.getOrDefault("x0",BigInteger.ZERO).compareTo(BigInteger.ONE)>=0,"Period explicit reserve consumed");
            check(held.getOrDefault("target",BigInteger.ZERO).compareTo(BigInteger.ONE)>=0,"Period reserve target missing");
        } finally {work.close();}
        check(b.reservedBytes()==0,"Period final reserve leaked");
    }
    static Map<String,BigInteger> exactCounts(PlanStep step,BigInteger multiplier) {
        var result=new LinkedHashMap<String,BigInteger>();
        if(step instanceof PlanStep.Batch b)result.put(b.recipe(),multiplier.multiply(BigInteger.valueOf(b.runs())));
        else if(step instanceof PlanStep.Repeat r)result.putAll(exactCounts(r.body(),multiplier.multiply(BigInteger.valueOf(r.times()))));
        else for(var child:((PlanStep.Sequence)step).children())exactCounts(child,multiplier).forEach((k,v)->result.merge(k,v,BigInteger::add));
        return result;
    }
    static PlanningBudget budget(java.util.function.BooleanSupplier cancel) {return new PlanningBudget(0,1_000_000,64L<<20,cancel,System::nanoTime);}
    static void replay(PlanStep step,List<GraphRecipe<String>> recipes,Map<String,Long> stock,Map<String,BigInteger> expected) {
        var held=new LinkedHashMap<String,BigInteger>();stock.forEach((k,v)->held.put(k,BigInteger.valueOf(v)));
        var byId=new LinkedHashMap<String,GraphRecipe<String>>();recipes.forEach(r->byId.put(r.id(),r));
        var counts=new LinkedHashMap<String,BigInteger>();CountPeriodPipelineTest.replay(step,byId,held,counts,new boolean[1]);
        check(counts.equals(expected),"Primitive count mismatch");
    }
    static void check(boolean ok,String message) {if(!ok)throw new AssertionError(message);}
}
