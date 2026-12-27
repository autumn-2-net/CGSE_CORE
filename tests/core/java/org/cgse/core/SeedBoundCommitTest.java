// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;

/** The proved minimum number of kinds is independent of pricing and of
 * optional storage for the next support master. A non-tight cut is not a proof. */
public final class SeedBoundCommitTest {
    private static void run(String mode) throws Exception {
        boolean two = mode.equals("two");
        boolean room = mode.equals("room");
        boolean before = mode.equals("before");
        Map<String,Long> seeds=two ? Map.of("A",8L,"B",4L) : Map.of("A",8L);
        var slots = new ArrayList<GraphRecipe.Slot<String>>();
        slots.add(new GraphRecipe.Slot<>("A",8));
        if (two) slots.add(new GraphRecipe.Slot<>("B",4));
        slots.add(new GraphRecipe.Slot<>("R",1));
        var output = new LinkedHashMap<>(seeds); output.put("T",1L);
        var rule = new GraphRecipe<>("make","make",slots, output);
        var held = new GraphPlan<>("T",1,true,new PlanStep.Batch(rule.id(),1),Map.of(rule.id(),rule),
                rule.inputs(),seeds,Map.of("R",1L),GraphPlan.Result.MISSING_INPUT,0,0);
        PlanVerifier.verify(held.fundedForVerification());
        var b = new PlanningBudget(0,2_000_000,64L<<20,()->false,System::nanoTime);
        var phase = SeedOptimization.class.getDeclaredField("phase");
        phase.setAccessible(true);
        try(var search = new SeedOptimization<>(new GraphCompiler<>(List.of(rule)),held,seeds,Map.of(),Set.of(),Set.of(),true,b)) {
            while (phase.getInt(search)!=2) if (search.step()) throw new AssertionError("missing support phase");
            boolean denied = false;
            long hold = room ? b.availableBytes() : 0;
            b.reserve(hold);
            try {
                if (!before) {
                    while (search.lowerBound()==0) if (search.step()) throw new AssertionError("no support evidence");
                    if (mode.equals("full")) while(!search.step()) {}
                }
            } catch(PlanningBudget.Exhausted exhausted) {
                if (!room || exhausted.limit()!=PlanningBudget.Limit.MEMORY_LIMIT) throw exhausted;
                denied = true;
            } finally { b.release(hold); }
            var answer=search.result();
            var proof=answer.seedOptimality();
            System.out.println(mode+" work="+b.nodes()+" lower="+search.lowerBound()+" refused="+denied+" proof="+proof);
            if (before || two) {
                if (proof!=null && (proof.cardinalityProven() || proof.quantitiesParetoProven()))
                    throw new AssertionError("insufficient lower bound was promoted");
            } else if (proof==null || !proof.cardinalityProven() || proof.lowerTypeBound()!=1 ||
                    !proof.fundedPreview() || proof.quantitiesParetoProven()!=mode.equals("full"))
                throw new AssertionError("closed support bound lost or premature quantity proof");
            if (room && !denied) throw new AssertionError("storage fault not triggered");
            PlanVerifier.verify(answer.fundedForVerification());
        }
        if (b.reservedBytes()!=0) throw new AssertionError("leak");
    }

    public static void main(String[] args) throws Exception {
        for (String m: args.length==0 ? new String[]{"before","two","tight","room","full"} : args) run(m);
    }
}
