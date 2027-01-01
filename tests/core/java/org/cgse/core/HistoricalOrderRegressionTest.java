// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
// Migrated from OrderRegression-b54f81cdd03e; immutable original remains under tests/probes.
package org.cgse.core;
import java.math.BigInteger;
import java.util.*;
public final class HistoricalOrderRegressionTest {
    static int cases,verified,unknown,missing;
    static void check(boolean value,String label){if(!value)throw new AssertionError(label);}
    static GraphPlan<String> solve(List<GraphRecipe<String>> rs,int amount,Map<String,Long> stock,boolean force){
        var budget=new PlanningBudget(0,3_000_000,128L<<20,()->false,System::nanoTime);
        return new GraphPlanner<>(new GraphCompiler<>(rs)).plan("C",amount,stock,false,force,budget);
    }
    static void verify(GraphPlan<String> p,Map<String,Long> stock,boolean force){
        PlanVerifier.verify(p);
        var held=new HashMap<>(p.initial());long produced=0;
        held.forEach((k,v)->check(v<=stock.getOrDefault(k,0L),"overdraw "+p.initial()+" stock="+stock));
        var cursor=new PlanCursor(p.steps());int runs=0;
        for(var batch=cursor.current();batch!=null;batch=cursor.current()){
            var recipe=p.recipes().get(batch.recipe());
            for(long i=0;i<batch.runs();i++){
                check(++runs<10000,"unexpected long probe witness");
                for(var in:recipe.inputs().entrySet())check(held.getOrDefault(in.getKey(),0L)>=in.getValue(),"cannot execute "+recipe.id()+" held="+held);
                recipe.inputs().forEach((k,v)->held.merge(k,-v,Long::sum));recipe.outputs().forEach((k,v)->held.merge(k,v,Long::sum));
                produced+=recipe.executionOutputs().getOrDefault("C",0L);
            }
            cursor.dispatched(batch.runs());
        }
        check(held.getOrDefault("C",0L)>=p.amount()+p.seeds().getOrDefault("C",0L),"short delivery "+held);
        for(var seed:p.seeds().entrySet())check(held.getOrDefault(seed.getKey(),0L)>=seed.getValue(),"seed lost");
        check(!force||produced>=p.amount(),"fresh output short "+produced+" / "+p.amount());
        verified++;
    }
    record State(int a,int b,int c,int fresh){}
    static boolean oracle(Map<String,Long> stock,int amount,boolean force){
        int a=stock.getOrDefault("A",0L).intValue(),b=stock.getOrDefault("B",0L).intValue(),c=stock.getOrDefault("C",0L).intValue();
        var first=new State(a,b,c,0);var seen=new HashSet<State>();var todo=new ArrayDeque<State>();seen.add(first);todo.add(first);
        while(!todo.isEmpty()){
            var s=todo.removeFirst();
            if(s.c>=amount&&(!force||s.fresh>=amount&&(s.a>a||s.b>b||s.c>c)))return true;
            if(s.a>=2&&s.b>=3){var n=new State(s.a-1,s.b-3,s.c+3,Math.min(amount,s.fresh+3));if(seen.add(n))todo.add(n);}
            if(s.c>=1){var n=new State(s.a+1,s.b,s.c-1,s.fresh);if(seen.add(n))todo.add(n);}
        }return false;
    }
    // Only main and recycle can fire. Each main needs two A up front and
    // leaves one of them behind. Use the shortest recycle prefix each time.
    static boolean funded(Map<String,Long> stock,int amount,boolean force){
        long initialA=stock.get("A"),initialC=stock.get("C");
        long a=initialA,b=stock.get("B"),c=initialC,made=0;
        if(!force&&c>=amount)return true;
        // Fewer than amount physical outputs allow at most k mains. A
        // balance alone then bounds the gain by this increasing function.
        long k=(amount-1L)/3;
        long smallerGain=3*k-Math.max(0,k-initialA);
        while(b>=3&&a+c>=2){
            long recycle=Math.max(0,2-a);
            a+=recycle;c-=recycle;
            a--;b-=3;c+=3;made+=3;
            if(c>=amount&&(!force||made>=amount&&c-initialC>smallerGain))return true;
        }
        return false;
    }
    static void review(GraphPlan<String> p,PlanningSnapshot<String> evidence,int amount,boolean funded,String label){
        check(evidence.requestedAmount()==amount,label+" wrong proof scope");
        // A bill by itself describes the displayed word. The independent
        // proof bit belongs to the original inventory and requested amount.
        if(funded)check(!evidence.status().originalInfeasible()&&p.status().proof() != PlanningStatus.Proof.INFEASIBLE,
                label+" false original infeasibility "+p.status());
        if(p.status().executable())check("C".equals(p.target())&&p.amount()==amount&&!p.preserveSeeds()&&
                p.missingExact().isEmpty()&&!evidence.status().originalInfeasible(),label+" wrong funded order");
    }
    static void randomized(){
        var rng=new Random(2026100301L);
        for(int sample=0;sample<180;sample++){
            var stock=Map.of("A",(long)rng.nextInt(4),"B",(long)rng.nextInt(16),"C",(long)rng.nextInt(7));int amount=1+rng.nextInt(12);
            for(boolean force:new boolean[]{false,true}){
                boolean ref=oracle(stock,amount,force),funded=funded(stock,amount,force);
                check(!funded||ref,"constructive witness contradicts BFS sample="+sample);
                for(int order=0;order<3;order++){
                    var rs=recipes(order==0);if(order>0)Collections.shuffle(rs,rng);
                    var budget=new PlanningBudget(0,3_000_000,128L<<20,()->false,System::nanoTime);
                    var work=new GraphPlanner<>(new GraphCompiler<>(rs)).begin("C",amount,stock,false,force,budget);
                    var p=PlanRetention.solve(work,budget);cases++;
                    review(p,work.latest(),amount,funded,"sample="+sample+" force="+force+" order="+order);
                    check(!p.status().executable()||ref,"false feasible sample="+sample+" force="+force+" stock="+stock+" amount="+amount+" first="+rs.get(0).id()+" result="+p.status()+" missing="+p.missing()+" counts="+p.patternTimes());
                    if(ref&&!p.status().executable()){if(p.missing().isEmpty())unknown++;else missing++;}
                    System.out.println("CASE "+sample+" "+force+" "+order+" "+ref+" "+p.status()+" "+stock+" "+amount);
                    if(p.status().executable())verify(p,stock,force);
                }
            }
            if(sample%30==29)System.out.println("RANDOM samples="+(sample+1)+" cases="+cases+" verified="+verified);
        }System.out.println("MATRIX cases="+cases+" verified="+verified+" oracle_possible_unknown="+unknown+" oracle_possible_missing="+missing);
    }
    static void countPath(){
        for(boolean force:new boolean[]{false,true})for(int amount=1;amount<=8;amount++)for(boolean order:new boolean[]{false,true}){
            var stock=Map.of("A",1L,"B",3L,"C",1L);var budget=new PlanningBudget(0,3_000_000,128L<<20,()->false,System::nanoTime);
            try(var work=new IntegerCountSearch<>(new GraphCompiler<>(recipes(order)),"C",amount,stock,Map.of(),Set.of(),Set.of(),false,force,budget,System.nanoTime())){
                while(!work.step()){}var p=work.result();boolean ref=oracle(stock,amount,force);
                check(!ref||!work.infeasible(),"false count infeasibility amount="+amount+" force="+force);
                check(p==null||ref,"invalid count witness amount="+amount+" force="+force);
                if(!force)check((p!=null)==ref,"nonforce count completeness");
                if(p!=null)verify(p,stock,force);cases++;
            }
        }
        System.out.println("COUNT PATH passed");
    }
    static void loops(){
        for(boolean fuel:new boolean[]{false,true}){
            var rs=List.of(recipe("out",Map.of("C",1L),Map.of("A",1L)),recipe("back",fuel?Map.of("A",1L,"fuel",1L):Map.of("A",1L),Map.of("C",1L)));
            var stock=Map.of("C",100L,"fuel",100L);
            var p=solve(rs,3,stock,true);
            check(!p.status().executable(),"unproductive turnover accepted fuel="+fuel+" counts="+p.patternTimes());cases++;
            p=solve(rs,3,stock,false);check(p.status().executable(),"stored output nonforce");verify(p,stock,false);cases++;
        }
        var productive=List.of(recipe("out",Map.of("C",1L),Map.of("A",1L)),recipe("back",Map.of("A",1L,"fuel",1L),Map.of("C",1L,"bonus",1L)));
        var byId=new LinkedHashMap<String,GraphRecipe<String>>();productive.forEach(r->byId.put(r.id(),r));
        var witness=PlanStep.repeat(new PlanStep.Sequence(List.of(new PlanStep.Batch("out",1),new PlanStep.Batch("back",1))),BigInteger.valueOf(3));
        var budget=new PlanningBudget(0,100_000,()->false);
        try(var candidate=new AllocationSearch.Candidate<>(witness,byId,"C",3,Map.of("C",100L,"fuel",3L),Map.of(),Set.of(),false,true,false,budget,System.nanoTime())){
            while(!candidate.step()){}check(candidate.plan==null,"baseline zero-target-gain protection changed");cases++;
        }
        var rs=List.of(recipe("make",Map.of("raw",1L),Map.of("C",1L)));
        var p=solve(rs,3,Map.of("C",100L,"raw",3L),true);check(p.status().executable()&&p.patternTimes().get("make")==3,"large existing target skips fresh production");verify(p,Map.of("C",100L,"raw",3L),true);cases++;
        System.out.println("LOOPS AND STORED TARGET passed");
    }
    static void mixedAndLowBudget(){
        var rs=List.of(recipe("out",Map.of("C",1L),Map.of("A",1L)),recipe("back",Map.of("A",1L,"fuel",1L),Map.of("C",1L)),recipe("make",Map.of("raw",1L),Map.of("C",1L)));
        var stock=Map.of("C",100L,"fuel",100L,"raw",1L);
        var p=solve(rs,3,stock,true);check(!p.status().executable(),"real output plus wasted circulation accepted");cases++;
        var map=new LinkedHashMap<String,GraphRecipe<String>>();rs.forEach(r->map.put(r.id(),r));
        for(long repetitions:new long[]{2,100,Long.MAX_VALUE})for(long work:new long[]{4000,100000}){
            var program=new PlanStep.Sequence(List.of(new PlanStep.Batch("out",repetitions),new PlanStep.Batch("back",repetitions),new PlanStep.Batch("make",1)));
            var budget=new PlanningBudget(0,work,()->false);
            try(var candidate=new AllocationSearch.Candidate<>(program,map,"C",3,Map.of("C",Long.MAX_VALUE,"fuel",Long.MAX_VALUE,"raw",1L),Map.of(),Set.of(),false,true,false,budget,System.nanoTime())){
                while(!candidate.step()){}check(candidate.plan==null,"mixed circulation low-budget candidate accepted n="+repetitions+" work="+work);cases++;
            }
        }
        System.out.println("MIXED AND LOW-BUDGET LARGE LOOPS passed");
    }
    static GraphRecipe<String> recipe(String id,Map<String,Long> in,Map<String,Long> out){return new GraphRecipe<>(id,id,in.entrySet().stream().map(e->new GraphRecipe.Slot<>(e.getKey(),e.getValue())).toList(),out);}
    static List<GraphRecipe<String>> recipes(boolean deadFirst){
        var rs=new ArrayList<GraphRecipe<String>>();
        rs.add(recipe("main",Map.of("A",2L,"B",3L),Map.of("A",1L,"C",3L)));
        rs.add(recipe("recycle",Map.of("C",1L),Map.of("A",1L)));
        for(int i=0;i<8;i++)rs.add(recipe("dead"+i,Map.of("X"+i,1L),Map.of("C",1L)));
        if(deadFirst)Collections.rotate(rs,-2);return rs;
    }
    private static boolean accepts(RecipeCountModel<String> model, int runs) {
        return model.constraints.stream().allMatch(row -> row.terms().getOrDefault(0, BigInteger.ZERO)
                .multiply(BigInteger.valueOf(runs)).compareTo(row.upper()) <= 0);
    }

    private static void modelChecks() {
        var recipes = List.of(recipe("make", Map.of("raw", 1L), Map.of("C", 1L)));
        var compiler = new GraphCompiler<>(recipes);
        var stock = Map.of("C", 100L, "raw", 3L);
        var budget = new PlanningBudget(0, 100_000, 128L << 20, () -> false, System::nanoTime);
        long charge;
        try (var model = RecipeCountModel.create(compiler, "C", 3, stock, Map.of(), Set.of(), Set.of(), true, budget)) {
            check(model.goal("C").equals(BigInteger.valueOf(3)), "stored target retained as mandatory reserve");
            check(!accepts(model, 2) && accepts(model, 3) && !accepts(model, 4), "fresh-production count bounds");
            var cert = new ExactRational[model.constraints.size()];
            Arrays.fill(cert, ExactRational.ZERO);
            cert[cert.length - 1] = ExactRational.ONE;
            check(model.certificate(cert).isEmpty(), "production row published as resource certificate");
            charge = budget.reservedBytes();
            check(charge > 0, "model uncharged");
        }
        check(budget.reservedBytes() == 0, "fresh model memory leak");
        for (boolean cached : new boolean[]{false, true}) {
            for (long bytes : new long[]{charge - 1, charge}) {
                var owner = cached ? compiler : new GraphCompiler<>(recipes);
                var tight = new PlanningBudget(0, 100_000, bytes, () -> false, System::nanoTime);
                try (var model = RecipeCountModel.create(owner, "C", 3, stock, Map.of(), Set.of(), Set.of(), true, tight)) {
                    check((model != null) == (bytes == charge), "sparse charge boundary changed with cache=" + cached);
                }
                check(tight.reservedBytes() == 0, "sparse charge boundary leaked memory");
            }
        }
        cases += 5;
        System.out.println("MODEL ROWS AND MEMORY passed charge=" + charge);
    }
    public static void main(String[]args){modelChecks();countPath();loops();mixedAndLowBudget();randomized();System.out.println("PASS cases="+cases+" sequentially_verified="+verified);}
}
