// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;

/** An inherited seed plan is not a replay receipt for another request.
 * Inject the same portfolio boundary for checked and unchecked paths. */
public final class SeedProductionReceiptTest {
    private static void set(Object owner,String name,Object value) throws Exception {
        var field = owner.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(owner,value);
    }

    private static GraphRecipe<String> rule(String id,Map<String,Long> in,Map<String,Long> out){
        return new GraphRecipe<>(id,id,in.entrySet().stream().sorted(Map.Entry.comparingByKey())
                .map(e -> new GraphRecipe.Slot<>(e.getKey(),e.getValue())).toList(),out);
    }

    private static void run(String mode) throws Exception {
        boolean zero = mode.equals("zero");
        boolean stale = mode.equals("stale");
        boolean child = mode.equals("child");
        boolean replay = mode.equals("replay");
        boolean inherited = mode.equals("inherited");
        var first = zero ? rule("first",Map.of("T",1L),Map.of("T",1L)) :
                replay ? rule("first",Map.of("S",1L,"R",1L),Map.of("M",1L)) :
                rule("first",Map.of("S",8L,"R",1L),Map.of("T",1L,"S",8L));
        var second = replay ? rule("second",Map.of("M",1L),Map.of("S",1L,"T",1L)) :
                rule("second",Map.of("S",4L,"R",1L),Map.of("S",4L,"T",1L));
        var compiler = new GraphCompiler<>(child || replay ? List.of(first,second) : List.of(first));
        var stock = zero ? Map.of("T",2L) : stale ? Map.of("S",8L) : replay ?
                Map.of("S",1L,"R",2L) : Map.of("S",8L,"R",1L);
        Map<String,Long> mandatory = replay ? Map.of("S",1L) : Map.of();
        var n = replay ? 2 : 1;
        var firstPlan = new GraphPlan<>("T",n,true,
                replay ? new PlanStep.Sequence(List.of(new PlanStep.Batch("first",2), new PlanStep.Batch("second",2))) :
                        new PlanStep.Batch("first",1),
                replay ? Map.of("first",first,"second",second) : Map.of("first",first),
                zero ? Map.of("T",2L) : replay ? Map.of("R",2L,"S",2L) : first.inputs(),
                zero ? Map.of("T",1L) : Map.of("S",replay ? 2L : 8L),
                replay ? Map.of("S",1L) : Map.of(),
                replay ? GraphPlan.Result.MISSING_SEED : GraphPlan.Result.FEASIBLE, 0, 0);
        PlanVerifier.verify(firstPlan.fundedForVerification());
        if (!zero) firstPlan.markNetProductionVerified();
        var b = new PlanningBudget(0,2_000_000,64L << 20,()->false,System::nanoTime);
        var work = new GraphPlanningWork<>(compiler,"T",n,stock,Set.of(),mandatory,true,true,b);
        var search = new SeedPortfolio<>(compiler,firstPlan,stock,mandatory,Set.of(),Set.of(),true,b);
        try {
            set(work,"seedOptimization",search);
            if (inherited || child) {
                set(work,"productionVerified",firstPlan);
                set(work,"verified",firstPlan);
            }
            if (child || replay) {
                while (!search.step()) {
                    var plan = search.result();
                    if (plan.feasible() && plan.seeds().equals(Map.of("S",replay ? 1L : 4L))) break;
                }
                PlanVerifier.verify(search.result());
                if (!search.result().feasible() ||
                        !search.result().seeds().equals(Map.of("S",replay ? 1L : 4L)))
                    throw new AssertionError("No new checked incumbent " + search.result().seeds());
            }
            var before = search.result();
            b.charge(b.remainingWork());
            var plan = work.limited(new PlanningBudget.Exhausted(PlanningBudget.Limit.SEARCH_LIMIT));
            System.out.println(mode + " answer=" + plan.result() + " seeds=" + plan.seeds());
            if (zero || stale) {
                if (plan.result()!=GraphPlan.Result.SEARCH_LIMIT || !plan.missingExact().isEmpty())
                    throw new AssertionError("Unproved portfolio entry approved");
            } else {
                if (!plan.feasible() || !PlanRetention.sameWitness(before,plan))
                    throw new AssertionError("Checked incumbent lost");
                PlanVerifier.verify(plan);
            }
        } finally {
            work.close();
            if (b.reservedBytes()!=0) throw new AssertionError("Leak " + b.reservedBytes());
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length==0) args="zero stale child replay inherited".split(" ");
        for (String mode : args) run(mode);
    }
}
