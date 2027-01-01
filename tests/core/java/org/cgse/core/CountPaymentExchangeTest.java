// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;

/** Direct physical witnesses, including a second parent whose slack is
 * different on a row that is redundant at the first parent alone. */
public final class CountPaymentExchangeTest {
    private static final String T = "deliver";
    private static final String A = "ore";
    private static final String C = "cold";
    private final List<GraphRecipe<String>> recipes = new ArrayList<>();
    private final Map<String, Long> stock = new LinkedHashMap<>();
    private final List<String> old = new ArrayList<>();
    private final List<Set<String>> parents = new ArrayList<>();
    private final long goal;
    private int pulls, steps;

    CountPaymentExchangeTest(long goal) { this.goal = goal; }

    private void rule(String id, long yield, Map<String, Long> need) {
        var slots = new ArrayList<GraphRecipe.Slot<String>>();
        need.forEach((key, v) -> slots.add(new GraphRecipe.Slot<>(key, v)));
        recipes.add(new GraphRecipe<>(id, id, slots, Map.of(T, yield)));
    }

    private static void require(boolean ok, String why) {
        if (!ok) throw new AssertionError(why);
    }

    private GraphPlan<String> receipt(GraphCompiler<String> compiler, PlanningBudget budget) {
        var selected = new LinkedHashMap<String, GraphRecipe<String>>();
        var word = new ArrayList<PlanStep>();
        var opening = new LinkedHashMap<String,Long>();
        for (String id : old) {
            var recipe = recipes.stream().filter(r -> r.id().equals(id)).findFirst().orElseThrow();
            selected.put(id,recipe);
            word.add(new PlanStep.Batch(id,1));
            recipe.inputs().forEach((key,v) -> opening.merge(key,v,Long::sum));
        }
        var paid = new LinkedHashMap<String,Long>();
        opening.forEach((k,v) -> {
            long z = v - stock.getOrDefault(k,0L);
            if (z > 0) paid.put(k,z);
        });
        var base = new GraphPlan<>(T, goal, false, new PlanStep.Sequence(word), selected, opening,
                Map.of(), paid, PlanningStatus.refill(false).in(PlanningStatus.Model.INCOMPLETE), 0, 0);
        var verify = new RefillWitnessCheck<>(compiler, stock, Set.of(), Map.of(), Set.of(), true, budget);
        try {
            while (!verify.step(base, true)) {}
            require(verify.accepted(),"invalid receipt");
        } finally { verify.reset(); }
        return base;
    }

    private GraphPlan<String> run(Set<String> excluded, int cancelAfter, long spare) {
        var compiler = new GraphCompiler<>(recipes);
        var budget = new PlanningBudget(0,1_000_000,1_000_000,0,16L << 20,() -> false,() -> 0L);
        var oldBill = receipt(compiler,budget);
        pulls = steps = 0;
        try (var model = RecipeCountModel.create(compiler,T,goal,stock,Map.of(),Set.of(),Set.of(),true,budget)) {
            require(model != null,"missing model");
            long withheld = Math.max(0, budget.availableBytes() - spare);
            require(budget.tryReserveSpare(withheld),"reserve");
            long baseline = budget.reservedBytes();
            long transfer = 0;
            try (var search = new CountPaymentExchange<>(model,oldBill,budget,parents.size(), rank -> {
                require(rank == pulls++, "repeated parent");
                if (parents.get(rank) == null) return null;
                return model.recipes.stream().map(r -> parents.get(rank).contains(r.id()) ? BigInteger.ONE : BigInteger.ZERO)
                        .toArray(BigInteger[]::new);
            })) {
                while (true) {
                    if (steps++ == cancelAfter) budget.cancel();
                    if (search.step(compiler,stock,Map.of(),Set.of(),excluded,true,System.nanoTime())) break;
                    require(steps < 5000,"stalled");
                }
                if (search.result != null) {
                    transfer = search.takeCharge();
                    require(transfer > 0, "witness unaccounted");
                    var next = search.result.missingExact();
                    var old = oldBill.missingExact();
                    require(!next.containsKey(T) && !old.equals(next), "target or tie");
                    for(var e:next.entrySet())
                        require(e.getValue().compareTo(old.getOrDefault(e.getKey(),BigInteger.ZERO)) <= 0,"out of domain");
                    require(search.result.refillOptimality() == null && search.result.seedOptimality() == null, "inherited proof");
                }
                return search.result;
            } finally {
                budget.release(transfer);
                require(budget.reservedBytes()==baseline, "lost accounting: "+(budget.reservedBytes()-baseline));
                budget.release(withheld);
            }
        } finally {
            require(budget.reservedBytes()==0,"lost model");
        }
    }

    private static CountPaymentExchangeTest ladder() {
        var test = new CountPaymentExchangeTest(10);
        test.stock.putAll(Map.of(C,8L,"slot0",1L,"slot1",1L,"single",1L));
        test.rule("oldA",4,Map.of(A,3L,C,3L));
        test.rule("oldB",4,Map.of(A,1L,C,3L));
        test.rule("oldC",2,Map.of(A,1L,C,2L));
        test.old.addAll(List.of("oldA","oldB","oldC"));
        test.rule("p",4,Map.of(C,4L,"slot0",1L));
        test.rule("q",4,Map.of(C,4L,"slot1",1L));
        test.rule("r",1,Map.of("single",1L));
        test.rule("u",4,Map.of(C,1L,"slot0",1L));
        test.rule("v",4,Map.of(C,1L,"slot1",1L));
        test.rule("w",2,Map.of(C,2L,A,1L));
        test.rule("bad",10,Map.of("forbidden",1L));
        test.parents.add(Set.of("p","q","r"));
        test.parents.add(Set.of("u","v"));
        return test;
    }

    private static void staged() {
        var t = ladder();
        var result = t.run(Set.of(),-1,Long.MAX_VALUE);
        require(t.pulls==2 && result!=null && result.missingExact().equals(Map.of(A,BigInteger.ONE)), "second parent");
        // The first parent has no insertion at all. Its empty neighborhood
        // cannot license dropping the next parent's strict improvement.
        var full = ladder();
        full.parents.set(0, new HashSet<>(full.recipes.stream().map(GraphRecipe::id).toList()));
        var improved = full.run(Set.of(), -1, Long.MAX_VALUE);
        require(improved != null && improved.missingExact().equals(Map.of(A,BigInteger.ONE)),
                "empty first neighborhood hid a valid second parent");
        var retired = ladder();
        retired.parents.set(1, null);
        require(retired.run(Set.of(), -1, Long.MAX_VALUE) == null, "used a retired point");
        int visits=t.steps;
        for(int cut=0;cut<visits;cut++) {
            var test = ladder();
            try {
                test.run(Set.of(),cut,Long.MAX_VALUE);
                throw new AssertionError("missed cancellation "+cut);
            } catch(CancellationException expected) {}
        }
        t.parents.remove(1);
        require(t.run(Set.of(),-1,Long.MAX_VALUE)==null,"single parent");
        require(ladder().run(Set.of("v"),-1,Long.MAX_VALUE)==null,"excluded binding");
        require(ladder().run(Set.of(),-1,1)==null,"unfunded workspace");
        var unavailable = ladder();
        unavailable.recipes.removeIf(r->r.id().equals("bad")||r.id().equals("w"));
        unavailable.rule("loop",11,Map.of(T,1L));
        unavailable.parents.clear();
        unavailable.parents.add(Set.of());
        require(unavailable.run(Set.of(),-1,Long.MAX_VALUE)==null,"paid the goal to start its own production");
        System.out.println("staged visits="+visits+" cancellation cuts="+visits);
    }

    private static void differential(int n, long seed) {
        Random random = new Random(seed);
        int offered=0, original=0;
        for (int k=0;k<n;k++) {
            int count=4+random.nextInt(8), active=1+random.nextInt(count-1), keys=1+random.nextInt(5);
            int[][] need=new int[count][keys];
            int[] gain=new int[count], stock=new int[keys], cap=new int[keys];
            int goal=1+random.nextInt(4), price=0;
            for(int i=0;i<count;i++){
                gain[i]=2+random.nextInt(8);
                if(i<active)goal+=gain[i];
                for(int j=0;j<keys;j++){
                    need[i][j]=1+random.nextInt(10);
                    if(i<active)stock[j]+=need[i][j];
                }
            }
            var test=new CountPaymentExchangeTest(goal);
            Map<String,Long> order=new LinkedHashMap<>();
            for(int j=0;j<keys;j++){
                stock[j]+=random.nextInt(4);
                cap[j]=j==0?1+random.nextInt(10):random.nextInt(9);
                price+=cap[j];
                test.stock.put("key"+j,(long)stock[j]);
                order.put("key"+j,(long)stock[j]+cap[j]);
            }
            test.rule("old",goal,order);
            test.old.add("old");
            var ids=new HashSet<String>();
            for(int i=0;i<count;i++){
                var m=new LinkedHashMap<String,Long>();
                for(int j=0;j<keys;j++)m.put("key"+j,(long)need[i][j]);
                String id="r"+i;
                if(i<active)ids.add(id);
                test.rule(id,gain[i],m);
            }
            Collections.shuffle(test.recipes,random);
            test.parents.add(ids);
            int minimum=price;
            for(int insert=active;insert<count;insert++)
                outer:for(int drop=-1;drop<active;drop++){
                    int total=gain[insert];
                    int[] input=need[insert].clone();
                    for(int i=0;i<active;i++)if(i!=drop){
                        total+=gain[i];
                        for(int j=0;j<keys;j++)input[j]+=need[i][j];
                    }
                    if(total<goal)continue;
                    int pay=0;
                    for(int j=0;j<keys;j++){
                        int gap=Math.max(0,input[j]-stock[j]);
                        if(gap>cap[j])continue outer;
                        pay+=gap;
                    }
                    minimum=Math.min(minimum,pay);
                }
            var actual=test.run(Set.of(),-1,Long.MAX_VALUE);
            if(minimum==price)require(actual==null,"ineligible "+k);
            else {
                offered++;
                require(actual!=null,"missed "+k);
                int units=actual.missingExact().values().stream().mapToInt(BigInteger::intValueExact).sum();
                // Physical pruning can eliminate redundant prefix batches.
                require(units<=minimum,"more expensive "+k+" "+units+" vs "+minimum);
                if(actual.status().executable())original++;
            }
        }
        System.out.println("random n="+n+" seed="+seed+" improved="+offered+" noCost="+original);
    }

    public static void main(String[] args) {
        staged();
        differential(512,77615449L);
    }
}
