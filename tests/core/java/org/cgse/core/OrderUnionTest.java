// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;

/** Force and ordinary control over the same empty-inventory order, without touching owner state. */
public final class OrderUnionTest {
    static final List<GraphRecipe<String>> CATALOG = List.of(
            new GraphRecipe<>("make","make",List.of(new GraphRecipe.Slot<>("A",1),
                    new GraphRecipe.Slot<>("feed",1)),Map.of("B",1L)),
            new GraphRecipe<>("return","return",List.of(new GraphRecipe.Slot<>("B",1)),Map.of("A",2L)),
            new GraphRecipe<>("finish","finish",List.of(new GraphRecipe.Slot<>("A",10)),Map.of("G",1L)),
            new GraphRecipe<>("fuel","fuel",List.of(new GraphRecipe.Slot<>("ore",1)),Map.of("feed",2L)));
    static final Set<Map<String,Long>> EXPECTED = Set.of(Map.of("B",5L),
            Map.of("B",4L,"ore",1L),Map.of("B",1L,"ore",4L));

    private static void run(boolean force, boolean cut, boolean reverse) {
        var now = new java.util.concurrent.atomic.AtomicLong();
        var b = new PlanningBudget(1000, 2_000_000, 64L << 20, () -> false, now::get);
        var recipes = new ArrayList<>(CATALOG);
        if (reverse) Collections.reverse(recipes);
        var w = new GraphPlanningWork<>(new GraphCompiler<>(recipes),"G",1,Map.of(),false,force,b)
                .catalysts(CatalystPolicy.MINIMAL);
        try {
            while (!w.step()) {
                var published = w.latest().plan();
                if (!cut || published == null || now.get() != 0) continue;
                var live = new HashSet<Map<String, Long>>();
                live.add(published.missing());
                for (var choice : published.alternatives()) live.add(choice.missing());
                if (live.containsAll(EXPECTED)) now.set(2_000_000_000L);
            }
            var p = w.result();
            var rows=new ArrayList<GraphPlan<String>>();
            rows.add(p);rows.addAll(p.alternatives());
            var seen=new LinkedHashSet<Map<String,Long>>();
            for(var q:rows) {
                if(!PlanRetention.preview(q) || !q.missingExact().equals(q.initialExact())
                        || !q.target().equals("G") || q.amount()!=1 || !q.seeds().isEmpty()
                        || !w.originalProofComplete() && !q.status().conditionalPreview()
                        || q!=p && !q.alternatives().isEmpty())
                    throw new AssertionError("Scope error "+q.status()+" "+q.missing());
                PlanVerifier.verify(q.fundedForVerification());
                if(!seen.add(q.missing())) throw new AssertionError("Duplicate funded bill "+q.missing());
            }
            if (cut && (now.get() == 0 || w.latest().status().stop() != PlanningStatus.Stop.TIMEOUT))
                throw new AssertionError("Deadline not exercised after publication");
            if (!seen.containsAll(EXPECTED)) throw new AssertionError("Lost a verified option " + seen);
        } finally {
            w.close();
            if(b.reservedBytes()!=0) throw new AssertionError("Charge leak");
        }
    }
    public static void main(String[] args) {
        for (boolean force : List.of(false, true)) for (boolean reverse : List.of(false, true))
            for (boolean cut : List.of(false, true)) run(force, cut, reverse);
    }
}
