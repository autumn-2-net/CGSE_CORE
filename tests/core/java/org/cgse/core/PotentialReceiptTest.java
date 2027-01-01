// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;
import java.util.*;
import java.math.BigInteger;

/** QuantityPotential is a projection. Only after checking the exact deficit
 * and every original producer can its certificate close this full request. */
public final class PotentialReceiptTest {
    private static GraphRecipe<String> arc(int n) {
        String id="trade"+n;
        return new GraphRecipe<>(id,id,List.of(new GraphRecipe.Slot<>("X",n==1 ? 2 : 1)),Map.of("T",1L));
    }
    private static PlanningBudget budget(long limit) {
        return new PlanningBudget(0,limit,4_000_000,0,64L<<20,()->false,System::nanoTime);
    }
    private static void wide() {
        for (int last=0;last<=1;last++) {
            var b=budget(4_000_000);
            var c=new GraphCompiler<>(List.of(arc(0)));
            // The same Long.MAX_VALUE firings need to leave one extra X.
            var stock=PlanningInventory.exactSnapshot(Map.of("X",BigInteger.valueOf(Long.MAX_VALUE).add(BigInteger.valueOf(last))));
            try (var model=RecipeCountModel.forBounds(c,"T",Long.MAX_VALUE,stock,Map.of("X",1L),Set.of(),Set.of(),b);
                 var p=new QuantityPotential<>(model,"T",c.catalog(),b)) {
                while(!p.step()) {}
                if (p.certificate().isEmpty() != (last==1)) throw new AssertionError("clipped opening stock");
            }
            if (b.reservedBytes()!=0) throw new AssertionError("wide pricing leaked");
        }
    }

    private enum Scope { PROJECTION, ANALYSIS, REQUEST }

    private static long collect(int n, Scope scope, long limit, boolean interrupt) {
        var b=budget(limit);
        var recipes=new ArrayList<GraphRecipe<String>>();
        int amount=n==257?3:2;
        var stock=new LinkedHashMap<String,Long>();
        if (n!=257) {
            for (int i=0;i<n;i++) recipes.add(arc(i));
            stock.put("X",1L);
        }
        else {
            // Same conservation law as QuantityPotentialTest, with an odd
            // final block to put the cut after the last original producer.
            recipes.add(new GraphRecipe<>("split","split",List.of(new GraphRecipe.Slot<>("A",1)),Map.of("B",2L)));
            recipes.add(new GraphRecipe<>("join","join",List.of(new GraphRecipe.Slot<>("B",2)),Map.of("A",1L)));
            stock.put("A",1L);
            for(int i=0;i<n-3;i++){
                String id="choice"+i, ci="C"+i;
                recipes.add(new GraphRecipe<>(id,id,List.of(new GraphRecipe.Slot<>("B",1),new GraphRecipe.Slot<>(ci,1)),Map.of("T",1L,ci,1L)));
                stock.put(ci,1L);
            }
            recipes.add(new GraphRecipe<>("make","make",List.of(new GraphRecipe.Slot<>("B",1)),Map.of("T",1L)));
        }
        var c=new GraphCompiler<>(recipes);
        try {
            if (scope==Scope.PROJECTION) {
                try (var model=RecipeCountModel.forBounds(c,"T",amount,stock,Map.of(),Set.of(),Set.of(),b);
                     var p=new QuantityPotential<>(model,"T",c.catalog(),b)) {
                    try {
                        while(!p.step()) {}
                    } catch (PlanningBudget.Exhausted stop) {
                        if (!interrupt || stop.limit()!=PlanningStatus.Stop.SEARCH_LIMIT) throw stop;
                        if (!p.certificate().isEmpty()) throw new AssertionError("published an incomplete proof");
                        return b.searchWork();
                    }
                    var weights=p.certificate();
                    if (interrupt || weights.isEmpty()) throw new AssertionError("unexpected certificate boundary n="+n);
                    BigInteger opening=BigInteger.ZERO;
                    for (var entry:weights.entrySet()) {
                        if (entry.getValue().signum()<0) throw new AssertionError("negative weight");
                        opening=opening.add(entry.getValue().multiply(BigInteger.valueOf(stock.getOrDefault(entry.getKey(),0L))));
                    }
                    if (weights.get("T").multiply(BigInteger.valueOf(amount)).compareTo(opening)<=0)
                        throw new AssertionError("no strict deficit");
                    for (var recipe:recipes) {
                        BigInteger balance=BigInteger.ZERO;
                        for (var entry:recipe.inputs().entrySet()) balance=balance.add(weights.getOrDefault(entry.getKey(),BigInteger.ZERO)
                                .multiply(BigInteger.valueOf(entry.getValue())));
                        for (var entry:recipe.outputs().entrySet()) balance=balance.subtract(weights.getOrDefault(entry.getKey(),BigInteger.ZERO)
                                .multiply(BigInteger.valueOf(entry.getValue())));
                        if (balance.signum()<0) throw new AssertionError("omitted producer "+recipe.id());
                    }
                }
            } else if (scope==Scope.ANALYSIS) {
                var analysis=new QuantityAnalysis<>(c,"T",amount,stock,Set.of(),Map.of(),Set.of(),b,true);
                try {
                    while(!analysis.step()) {}
                    if(!analysis.blocked()) throw new AssertionError("lost quantity proof n="+n);
                } finally { analysis.discard(); }
            } else {
                var work=new GraphPlanningWork<>(c,"T",amount,stock,Set.of(),Map.of(),false,true,b).missingPreview(false);
                try {
                    while(!work.step()) {}
                    if (work.result().status().proof() != PlanningStatus.Proof.INFEASIBLE || !work.originalProofComplete())
                        throw new AssertionError("lost full proof n="+n+" result="+work.result().status());
                } finally { work.close(); }
            }
            return b.searchWork();
        } finally {
            if (b.reservedBytes()!=0) throw new AssertionError("leaked "+scope+" n="+n);
        }
    }

    public static void main(String[] args) {
        wide();
        for (int n:new int[]{1,193,257}) for (var scope:Scope.values()) {
            // Measure the complete end-to-end receipt, then repeat with no
            // allowance after the last check. Never force a private phase.
            long paid=collect(n,scope,4_000_000,false);
            collect(n,scope,paid,false);
            if (scope==Scope.PROJECTION) collect(n,scope,paid-1,true);
        }
    }
}
