// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;

/** Force and ordinary control over the same empty-inventory order, without touching owner state. */
public final class OrderUnionTest {
    private static final List<GraphRecipe<String>> CATALOG = List.of(
            new GraphRecipe<>("make","make",List.of(new GraphRecipe.Slot<>("A",1),
                    new GraphRecipe.Slot<>("feed",1)),Map.of("B",1L)),
            new GraphRecipe<>("return","return",List.of(new GraphRecipe.Slot<>("B",1)),Map.of("A",2L)),
            new GraphRecipe<>("finish","finish",List.of(new GraphRecipe.Slot<>("A",10)),Map.of("G",1L)),
            new GraphRecipe<>("fuel","fuel",List.of(new GraphRecipe.Slot<>("ore",1)),Map.of("feed",2L)));
    private static final Set<Map<String,Long>> EXPECTED = Set.of(Map.of("B",5L),
            Map.of("B",4L,"ore",1L),Map.of("B",1L,"ore",4L));

    private static final class Clock implements java.util.function.LongSupplier {
        boolean cut, expired;
        @Override public long getAsLong() {
            if (!cut || expired) return expired ? 2_000_000_000L : 0L;
            boolean join=false;
            for (var frame : Thread.currentThread().getStackTrace()) {
                if (frame.getClassName().equals(RefillPublication.class.getName())) join=true;
                if (join && frame.getClassName().equals(RefillPlanningSearch.class.getName())) {
                    expired=true;
                    return 2_000_000_000L;
                }
            }
            return 0;
        }
    }

    private static void run(String mode) {
        var clock=new Clock();
        clock.cut=!mode.startsWith("whole");
        var b=new PlanningBudget(1000,2_000_000,2_000_000,8192,64L<<20,
                ()->false,clock,mode.endsWith("Next"));
        boolean force=mode.contains("Force");
        var w=new GraphPlanningWork<>(new GraphCompiler<>(CATALOG),"G",1,Map.of(),false,force,b)
                .catalysts(CatalystPolicy.MINIMAL);
        try {
            GraphPlan<String> p;
            try {
                while(!w.step()) {}
                p=w.result();
            } catch(PlanningBudget.Exhausted ex) {
                if(ex.limit()!=PlanningBudget.Limit.TIMEOUT || !clock.expired) throw ex;
                p=w.limited(ex);
            }
            var rows=new ArrayList<GraphPlan<String>>();
            rows.add(p);rows.addAll(p.alternatives());
            var seen=new LinkedHashSet<Map<String,Long>>();
            for(var q:rows) {
                if(!PlanRetention.preview(q) || !q.missingExact().equals(q.initialExact())
                        || !q.target().equals("G") || q.amount()!=1 || !q.seeds().isEmpty()
                        || !w.originalProofComplete() && !q.conditionalPreview()
                        || q!=p && !q.alternatives().isEmpty())
                    throw new AssertionError("Scope error "+q.result()+" "+q.missing());
                PlanVerifier.verify(q.fundedForVerification());
                if(!seen.add(q.missing())) throw new AssertionError("Duplicate funded bill "+q.missing());
            }
            if (clock.cut && !clock.expired) throw new AssertionError("Missed merge deadline");
            if (seen.isEmpty()) throw new AssertionError("No paid bill was retained");
            if(!clock.cut && !seen.containsAll(EXPECTED)) throw new AssertionError("Control choices lost");
        } finally {
            w.close();
            if(b.reservedBytes()!=0) throw new AssertionError("Charge leak");
        }
    }
    public static void main(String[] args) {
        for(String m:args.length==0?"whole wholeForce wholeNext wholeForceNext cut cutForce cutNext cutForceNext".split(" "):args)
            run(m);
    }
}
