package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import static org.cgse.core.GeneralSearchReview.*;

public class CompletionReview {
    static void supports() {
        Random random=new Random(26092645);int cuts=0,checks=0;
        for(int test=0;test<500;test++) {
            List<GraphRecipe<String>> recipes=new ArrayList<>();
            for(int i=0;i<5;i++) {
                Map<String,Long> in=new HashMap<>(),out=new HashMap<>();
                in.put("f",1L);in.put("c"+random.nextInt(3),1L+random.nextInt(2));
                out.put("c"+random.nextInt(3),1L);if(random.nextBoolean())out.put("p",1L);
                recipes.add(r("r"+i,in,out));
            }
            var b=budget();var choice=List.of("c0","c1","c2");var base=Map.of("f",z(4));var loans=Map.of("c0",z(2),"c1",z(2),"c2",z(2));
            var support=new SeedSupport<>(recipes,choice,base,loans,Set.of(),Set.of(),"p",1,true,b);
            boolean[] feasible=new boolean[8];
            for(int mask=0;mask<8;mask++) {
                var initial=new HashMap<>(base);var goal=new HashMap<String,BigInteger>();goal.put("p",z(1));
                for(int i=0;i<3;i++)if((mask&(1<<i))!=0){initial.put(choice.get(i),z(2));goal.put(choice.get(i),z(2));}
                feasible[mask]=bfs(recipes,initial,goal);
            }
            for(int mask=0;mask<8;mask++) {
                BitSet selected=BitSet.valueOf(new long[]{mask});BitSet cut=support.conflict(selected);
                if(cut==null)continue;cuts++;check(support.verified(cut),"cut replay failed");
                for(int other=0;other<8;other++)if(!cut.intersects(BitSet.valueOf(new long[]{other}))){checks++;check(!feasible[other],"startup clause removed feasible seed set");}
            }
        }
        System.out.println("SUPPORT_CUTS models=500 cuts="+cuts+" independent_completions="+checks);
    }
    static void globalSeeds() {
        int zeroProofs = 0;
        for (int groups : new int[]{4, 8, 12}) {
            if (seedPairs(groups, false)) zeroProofs++;
            seedPairs(groups, true);
        }
        check(zeroProofs >= 2, "lost zero-loan proofs in the open pairs");
    }

    // The original out/back catalog permits a real debit of a, with b available
    // for the next launch. The control has two competing, mandatory return loans.
    static boolean seedPairs(int groups, boolean selfReturn) {
        var recipes = new LinkedHashMap<String, GraphRecipe<String>>();
        var inputs = new LinkedHashMap<String,Long>();
        var stock = new LinkedHashMap<String,Long>();
        var loans = new LinkedHashMap<String,Long>();
        var steps = new ArrayList<String>();
        stock.put("f", (long) groups);
        for (int i = 0; i < groups; i++) {
            String a = "a"+i, b = "b"+i, x = "x"+i;
            var out = r("out"+i, Map.of(a,1L,"f",1L), Map.of(selfReturn ? a : b,1L,x,1L));
            var back = selfReturn ? r("back"+i, Map.of(b,1L,"f",1L), Map.of(b,1L,x,1L))
                                  : r("back"+i, Map.of(b,1L), Map.of(a,1L));
            recipes.put(out.id(), out);
            recipes.put(back.id(), back);
            stock.put(a,1L); stock.put(b,1L); loans.put(a,1L); loans.put(b,1L);
            inputs.put(x,1L);
            steps.add(out.id());
            if (!selfReturn) steps.add(back.id());
        }
        recipes.put("finish", r("finish",inputs,Map.of("p",1L)));
        steps.add("finish");
        var original = List.copyOf(recipes.values());
        var inc = plan(original, steps, loans, stock, 1);
        boolean proven;
        var budget = budget();
        try (var search = new SeedOptimization<>(new GraphCompiler<>(original), inc, stock,
                Map.of(), Set.of(), Set.of(), true, budget)) {
            while (!search.step()) {}
            var result = search.result();
            checkPairs(result, groups, selfReturn, recipes, stock);
            var proof = result.seedOptimality();
            check(proof != null && proof.types() == result.seeds().size()
                    && proof.cardinalityProven() == search.cardinalityProven()
                    && proof.quantitiesParetoProven() == search.amountsProven(), "pair proof handoff");
            if (selfReturn) {
                check(proof.lowerTypeBound() == groups && search.cardinalityProven() && search.amountsProven(),
                        "pair minimum not certified "+budget.diagnostics());
            } else {
                // One out per group and then finish is a zero-loan execution.
                // A positive incumbent can be sound but cannot be proved minimal.
                check(proof.lowerTypeBound() == 0, "invalid pair support bound");
                if (!result.seeds().isEmpty())
                    check(!search.cardinalityProven() && !search.amountsProven(), "false pair minimum");
            }
            System.out.println("GLOBAL_SEEDS selfReturn="+selfReturn+" "+(2*groups)+"->"+result.seeds().size()
                    +" optimum="+(selfReturn ? groups : 0)+" proven="+search.cardinalityProven()+" work="+budget.nodes());
            proven = search.cardinalityProven();
        }
        check(budget.reservedBytes()==0, "seed resources retained");
        if (!selfReturn) {
            // The planner starts from the order, without a prescribed closed word.
            var b = budget();
            var plan = new GraphPlanner<>(new GraphCompiler<>(original)).plan("p", 1, stock, true, true, b);
            checkPairs(plan, groups, false, recipes, stock);
            check(plan.seeds().isEmpty(), "the order can spend ordinary a and recover it from b");
            check(b.reservedBytes() == 0, "pair planner memory");
        }
        return proven;
    }

    static void checkPairs(GraphPlan<String> result, int groups, boolean selfReturn,
                           Map<String,GraphRecipe<String>> recipes, Map<String,Long> stock) {
        check(result.status().executable() && result.preserveSeeds() && result.missingExact().isEmpty()
                && result.target().equals("p") && result.amount()==1, "unfunded order");
        PlanVerifier.verify(result);
        PlanVerifier.verifyRuntimeInventory(result);
        check(covers(exact(stock), result.initialExact()), "unavailable inventory");
        var end = execute(result.steps(), recipes, result, exact(stock));
        check(z(1).equals(end.remove("p")) && !end.containsKey("f"), "delivery or fuel");
        check(covers(end, exact(result.seeds())), "unpaid return loan");
        var expected = new LinkedHashMap<String,Long>();
        for (int i = 0; i < groups; i++) {
            String a = "a"+i, b = "b"+i;
            if (selfReturn) {
                // Each unique x producer pays one unit of scarce fuel. Exactly one
                // of the two loans must be used and returned for every group.
                boolean usedA = result.patternTimesExact().containsKey("out"+i);
                check(usedA != result.patternTimesExact().containsKey("back"+i), "pair choice");
                expected.put(usedA ? a : b, 1L);
            } else {
                // Recover after delivery using only the original catalog. This
                // separate word cannot finance any step of the order itself.
                if (!end.containsKey(a)) {
                    end = fire(end, recipes.get("back"+i));
                } else if (!end.containsKey(b)) {
                    // The inverse endpoint can restart with one new unit of
                    // terminal fuel, producing one independent coproduct.
                    end.merge("f", z(1), BigInteger::add);
                    end = fire(end, recipes.get("out"+i));
                    check(end != null && z(1).equals(end.remove("x"+i)), "restart coproduct "+i);
                }
                check(end != null && z(1).equals(end.get(a)) && z(1).equals(end.get(b)), "cannot restart pair "+i);
            }
        }
        var restored = exact(stock);
        restored.remove("f");
        check(restored.equals(end), "unexplained final inventory");
        if (selfReturn) check(result.seeds().equals(expected), "wrong seed pairs "+result.seeds());
        else {
            var word = PrimitivePlanOracle.summary(result.steps(), recipes, new IdentityHashMap<>());
            check(covers(result.initialExact(), word.need()), "pair prefix overdraw");
            for (int i = 0; i < groups; i++) {
                for (String k : List.of("a"+i, "b"+i)) {
                    if (word.delta().getOrDefault(k, z(0)).signum() >= 0)
                        check(z(result.seeds().getOrDefault(k, 0L)).compareTo(word.need().getOrDefault(k,z(0))) >= 0,
                                "undeclared pair return "+k);
                }
            }
        }
    }

    static Map<String,BigInteger> execute(PlanStep step, Map<String,GraphRecipe<String>> catalog,
                                          GraphPlan<String> plan, Map<String,BigInteger> bag) {
        if (step instanceof PlanStep.Batch batch) {
            var recipe = catalog.get(batch.recipe());
            check(recipe != null && recipe.equals(plan.recipes().get(batch.recipe())), "binding drift");
            for (long i = 0; i < batch.runs(); i++) {
                bag = fire(bag, recipe);
                check(bag != null, "input borrowed from future");
            }
        } else if (step instanceof PlanStep.Sequence sequence) {
            for (var child : sequence.children()) bag = execute(child, catalog, plan, bag);
        } else if (step instanceof PlanStep.Repeat repeat) {
            for (long i = 0; i < repeat.times(); i++) bag = execute(repeat.body(), catalog, plan, bag);
        } else throw new AssertionError(step);
        return bag;
    }
    static void recurrence() {
        for(long n:new long[]{1,1000000,Long.MAX_VALUE/14}) {
            var recipes=List.of(r("base",Map.of("c",1L,"f",1L),Map.of("b",1L)),r("middle",Map.of("b",2L),Map.of("c",7L)),r("finish",Map.of("b",10L),Map.of("p",1L)));
            var b=budget();var stock=Map.of("c",2L,"f",14*n);
            try(var model=CountScheduleInput.fixed(recipes,Map.of("p",z(n)),stock,Set.of(),b);
                var search=new CountSchedule<>(model,new BigInteger[]{z(n).multiply(z(14)),z(n).multiply(z(2)),z(n)},b)) {
                while(!search.step()){}check(search.result()==CountSchedule.Result.WITNESS,"interior recurrence missing");
                var by=new LinkedHashMap<String,GraphRecipe<String>>();recipes.forEach(r->by.put(r.id(),r));
                var p=new GraphPlan<>("p",n,true,search.witness(),by,stock,Map.of("c",2L),Map.of(),PlanningStatus.funded(),0,0);
                PlanVerifier.verify(p);
                var expected=Map.of("base",z(n).multiply(z(14)),"middle",z(n).multiply(z(2)),"finish",z(n));
                check(expected.equals(multiplicities(p.steps()))&&expected.equals(p.patternTimesExact()),"counts changed");
                var summary=PrimitivePlanOracle.summary(p.steps(),by,new IdentityHashMap<>());
                check(covers(exact(stock),summary.need()),"interior prefix not funded");
                check(summary.delta().get("c").signum()==0 && summary.delta().get("b").signum()==0
                  && summary.delta().get("f").equals(z(-14*n)) && summary.delta().get("p").equals(z(n)),
                  "interior cut did not close");
                System.out.println("INTERIOR_CUT n="+n+" work="+b.nodes());
            }
            check(b.reservedBytes()==0,"schedule resources retained");
        }
    }
    static void allocation() {
        Random random=new Random(261545);int reached=0;
        for(int test=0;test<500;test++) {
            var rs=new ArrayList<GraphRecipe<String>>();var stock=new LinkedHashMap<String,Long>();
            for(int i=0;i<5;i++)stock.merge("k"+random.nextInt(4),1L,Long::sum);
            for(int i=0;i<6;i++) {
                var in=new HashMap<String,Long>();var out=new HashMap<String,Long>();
                for(int k=0;k<1+random.nextInt(2);k++){in.merge("k"+random.nextInt(4),1L,Long::sum);out.merge("k"+random.nextInt(4),1L,Long::sum);}
                rs.add(r("r"+i,in,out));
            }
            long amount=1+random.nextInt(4);boolean ref=bfs(rs,exact(stock),Map.of("k3",z(amount)));var b=budget();
            var search=new AllocationSearch<>(new GraphCompiler<>(rs),"k3",amount,stock,Set.of(),Map.of(),false,false,Set.of(),b,System.nanoTime());
            while(!search.step()){}var p=search.result();search.discard();
            check(!ref||p!=null,"allocation missed finite witness "+test);
            if(p!=null){reached++;check(ref,"allocation false witness");PlanVerifier.verify(p);}
            check(b.reservedBytes()==0,"allocation resources retained "+b.reservedBytes());
        }
        System.out.println("ALLOCATION_SLEEP models=500 reached="+reached+" misses=0");
    }
    static void continuations() throws Exception {
        var rs=List.of(r("out",Map.of("a",1L,"f",1L),Map.of("b",1L,"p",1L)),r("back",Map.of("b",1L),Map.of("a",1L)));
        var b=budget();int pauses=0;long previous=0;
        try(var search=new IntegerCountSearch<>(new GraphCompiler<>(rs),"p",1000000000L,Map.of("a",1L,"f",1000000000L),Map.of("a",1L),Set.of(),Set.of(),true,true,b,System.nanoTime())) {
            var turns = new AnytimeQueue(b);
            turns.add(search);
            while(true) {
                boolean done;
                try(var turn=turns.select().begin()) {
                    do { done=search.step(); } while(!done&&!turn.yielded());
                }
                check(b.nodes()>=previous,"work refunded");previous=b.nodes();
                if(done)break;
                pauses++;
                check(!search.infeasible(),"paused search called infeasible");
            }
            check(search.result()!=null,"lost retained count witness");PlanVerifier.verify(search.result());
        }
        check(pauses>0,"no request handoff");check(b.reservedBytes()==0,"paused workspace leak "+b.reservedBytes());
        System.out.println("CONTINUATIONS forced_pauses="+pauses+" cumulative_work="+b.nodes()+" long_order_verified=true");
    }
    public static void main(String[]args)throws Exception{supports();globalSeeds();recurrence();allocation();continuations();}
}
