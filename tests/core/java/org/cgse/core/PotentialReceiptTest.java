// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;
import java.util.*;
import java.math.BigInteger;

/** QuantityPotential is a projection. Only after checking the exact deficit
 * and every original producer can its certificate close this full request. */
public final class PotentialReceiptTest {
    private static Object get(Object obj,String name) throws Exception {
        var f=obj.getClass().getDeclaredField(name); f.setAccessible(true); return f.get(obj);
    }
    private static void mount(Object obj,String name,Object value) throws Exception {
        var f=obj.getClass().getDeclaredField(name); f.setAccessible(true); f.set(obj,value);
    }
    private static GraphRecipe<String> arc(int n) {
        String id="trade"+n;
        return new GraphRecipe<>(id,id,List.of(new GraphRecipe.Slot<>("X",n==1 ? 2 : 1)),Map.of("T",1L));
    }
    private static PlanningBudget budget() {
        return new PlanningBudget(0,4_000_000,4_000_000,0,64L<<20,()->false,System::nanoTime,true);
    }
    private static void wide() throws Exception {
        var b=budget();
        var c=new GraphCompiler<>(List.of(arc(0)));
        // Long.MAX_VALUE firings leave 1 X at the end. The unit weights
        // satisfy equality, not a deficit, with this exact opening stock.
        var stock=PlanningInventory.exactSnapshot(Map.of("X",BigInteger.valueOf(Long.MAX_VALUE).add(BigInteger.ONE)));
        try (var model=RecipeCountModel.forBounds(c,"T",Long.MAX_VALUE,stock,Map.of("X",1L),Set.of(),Set.of(),b);
             var p=new QuantityPotential<>(model,"T",c.catalog(),b)) {
            var method=QuantityPotential.class.getDeclaredMethod("deficit",Map.class); method.setAccessible(true);
            boolean bad=(boolean)method.invoke(p,Map.of("X",BigInteger.ONE,"T",BigInteger.ONE));
            while(!p.step()) {}
            if (bad || !p.certificate().isEmpty()) throw new AssertionError("internal potential deficit clipped opening stock");
        }
    }
    private static void collect(String mode) throws Exception {
        var b=budget();
        var recipes=new ArrayList<GraphRecipe<String>>();
        int n=mode.startsWith("many") ? 257 : mode.startsWith("mixed") ? 193 : 1;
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
        var work=new GraphPlanningWork<>(c,"T",amount,stock,Set.of(),Map.of(),false,true,b).missingPreview(false);
        try {
            var q=new QuantityAnalysis<>(c,"T",amount,stock,Set.of(),Map.of(),Set.of(),b,true);
            if (n==1) {
                var model=RecipeCountModel.forBounds(c,"T",amount,stock,Map.of(),Set.of(),Set.of(),b);
                var p=new QuantityPotential<>(model,"T",c.catalog(),b);
                mount(q,"model",model); mount(q,"potential",p); mount(q,"phase",9);
            } else {
                // Run ordinary quantity preprocessing until its own sparse arm.
                while(!q.sparsePotential() || (int)get(q,"phase")==8)
                    if(q.step()) throw new AssertionError("preempted before potential "+q.blocked());
            }
            mount(work,"quantities",q); mount(work,"phase",12);
            var p=(QuantityPotential<?>)get(q,"potential");
            if(p==null) throw new AssertionError("missing potential");
            for(int i=0;i<100000;i++) {
                if ((int)get(p,"phase")==5 && (int)get(p,"index")==n-1) {
                    // 3 checks (owner, quantity, potential), 2 coefficient
                    // checks and 2 one-word products for the final recipe.
                    if(!mode.contains("control")) b.charge(b.remainingWork()-7);
                    while(!work.step()) {}
                    if (p.certificate().isEmpty() || work.result().result()!=GraphPlan.Result.INFEASIBLE || !work.originalProofComplete())
                        throw new AssertionError("lost complete exact certificate at handoff");
                    return;
                }
                if(work.step()) throw new AssertionError("missed certificate boundary "+work.result().result()+" p="+p.certificate());
            }
            throw new AssertionError("probe did not terminate");
        } finally { work.close(); }
    }
    public static void main(String[] args) throws Exception {
        for (var mode : args.length==0 ? new String[]{"wide","control","cut","manycontrol","manycut","mixedcontrol","mixedcut"} : args)
            if(mode.equals("wide")) wide(); else collect(mode);
    }
}
