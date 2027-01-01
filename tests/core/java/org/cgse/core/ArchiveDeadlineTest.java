// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;

/** Move only the logical deadline on the same forced, empty-inventory order. */
public final class ArchiveDeadlineTest {
    private static final List<GraphRecipe<String>> CATALOG = List.of(
            new GraphRecipe<>("make","make",List.of(new GraphRecipe.Slot<>("A",1),
                    new GraphRecipe.Slot<>("feed",1)),Map.of("B",1L)),
            new GraphRecipe<>("return","return",List.of(new GraphRecipe.Slot<>("B",1)),Map.of("A",2L)),
            new GraphRecipe<>("finish","finish",List.of(new GraphRecipe.Slot<>("A",10)),Map.of("G",1L)),
            new GraphRecipe<>("fuel","fuel",List.of(new GraphRecipe.Slot<>("ore",1)),Map.of("feed",2L)));
    private static final Set<Map<String,Long>> EXPECTED = Set.of(Map.of("B",5L),
            Map.of("B",4L,"ore",1L),Map.of("B",1L,"ore",4L));

    private static Set<Map<String,Long>> at(int cut, Set<Integer> events) {
        boolean[] elapsed={false};
        var b=new PlanningBudget(1000,2_000_000,2_000_000,8192,64L<<20,
                () -> false, () -> elapsed[0] ? 2_000_000_000L : 0L);
        var w=new GraphPlanningWork<>(new GraphCompiler<>(CATALOG),"G",1,Map.of(),false,true,b)
                .catalysts(CatalystPolicy.MINIMAL);
        try {
            GraphPlan<String> p;
            boolean stopped=false;
            long expiredAt = -1;
            try {
                int step = 0;
                long revision = -1;
                while (!w.step()) {
                    step++;
                    var published = w.latest();
                    if (published.plan() != null && revision != published.revision()) {
                        revision = published.revision();
                        events.add(step);
                    }
                    if (step == cut) {
                        expiredAt = b.nodes();
                        elapsed[0] = true;
                    }
                }
                if (cut == 0) events.add(step);
                p=w.result();
            } catch(PlanningBudget.Exhausted ex) {
                if(ex.limit()!=PlanningStatus.Stop.TIMEOUT || !elapsed[0]) throw ex;
                long before=b.nodes();
                p=w.limited(ex);
                if(before!=b.nodes()) throw new AssertionError("Spent work after deadline");
                stopped=true;
            }
            if (elapsed[0] && b.lastObservedLimit()==PlanningStatus.Stop.TIMEOUT
                    && w.latest().status().stop()==PlanningStatus.Stop.TIMEOUT) stopped=true;
            // A deadline during optional labeling may complete the
            // request normally. It cannot pay for any further search.
            if (cut > 0 && (!elapsed[0] || expiredAt != b.nodes() ||
                    b.lastObservedLimit() != PlanningStatus.Stop.TIMEOUT ||
                    !stopped && w.latest().status().stop() != PlanningStatus.Stop.COMPLETED)) throw new AssertionError("missed deadline " + cut);
            if(w.result()!=p || !w.step() || w.result()!=p) throw new AssertionError("Receipt changed");
            var rows=new ArrayList<GraphPlan<String>>();
            rows.add(p); rows.addAll(p.alternatives());
            var seen=new LinkedHashSet<Map<String,Long>>();
            for(var q:rows) {
                if(!PlanRetention.preview(q) || q.status().executable() || !q.missingExact().equals(q.initialExact())
                        || !q.target().equals("G") || q.amount()!=1 || !q.seeds().isEmpty()
                        || !w.originalProofComplete() && !q.status().conditionalPreview()
                        || !seen.add(q.missing()) || q!=p && !q.alternatives().isEmpty())
                    throw new AssertionError("Scope, duplicate or proof error "+q.status()+" "+q.missing());
                PlanVerifier.verify(q.fundedForVerification());
                if(SequenceSummary.of(q.steps(),q.recipes()).delta("G").signum()<=0)
                    throw new AssertionError("Order paid with its own target");
            }
            if(!stopped && !seen.containsAll(EXPECTED)) throw new AssertionError("Full order lost a known choice");
            return seen;
        } finally {
            w.close();
            if(b.reservedBytes()!=0) throw new AssertionError("Charge leak");
        }
    }

    private static void scope() {
        // Stock B5 is sufficient for the full model. A reduced view with only finish cannot use it.
        for (boolean restricted : new boolean[]{false,true}) {
            var c=restricted?new GraphCompiler<>(List.of(CATALOG.get(2)),GraphMode.ACYCLIC,CATALOG):
                    new GraphCompiler<>(CATALOG);
            var b=new PlanningBudget(0,2_000_000,2_000_000,8192,64L<<20,()->false,System::nanoTime);
            var w=new GraphPlanningWork<>(c,"G",1,Map.of("B",5L),Set.of(),Map.of(),false,true,b,
                    restricted?GraphMode.ACYCLIC:GraphMode.FULL).catalysts(CatalystPolicy.MINIMAL);
            try {
                while (!w.step()) {}
                var p=w.result();
                if(w.originalProofComplete()) throw new AssertionError("Transferred negative proof");
                if(restricted) {
                    if(!p.status().conditionalPreview() || !p.missing().equals(Map.of("A",10L)) || p.seedOptimality()!=null)
                        throw new AssertionError("Wrong status for a restricted graph");
                    PlanVerifier.verify(p.fundedForVerification());
                } else {
                    if(!p.status().executable() || !p.missing().isEmpty()) throw new AssertionError("Missed B5 route");
                    PlanVerifier.verify(p);
                }
            } finally { w.close(); if(b.reservedBytes()!=0) throw new AssertionError("scope leak"); }
        }
    }

    private static void cancel() {
        var b=new PlanningBudget(0,2_000_000,2_000_000,8192,64L<<20,()->false,System::nanoTime);
        var w=new GraphPlanningWork<>(new GraphCompiler<>(CATALOG),"G",1,Map.of(),false,true,b)
                .catalysts(CatalystPolicy.MINIMAL);
        try {
            while (w.latest().plan() == null && !w.step()) {}
            if (w.latest().plan() == null) throw new AssertionError("no verified bill");
            PlanVerifier.verify(w.latest().plan().fundedForVerification());
            b.cancel();
            try { w.step(); throw new AssertionError("Cancelled request returned a paid bill"); }
            catch (java.util.concurrent.CancellationException expected) {
            }
        } finally { w.close(); if(b.reservedBytes()!=0) throw new AssertionError("cancel leak"); }
    }

    public static void main(String[] args) {
        scope();
        cancel();
        var events = new TreeSet<Integer>();
        var complete = at(0, events);
        if (events.size() < 2 || !complete.containsAll(EXPECTED))
            throw new AssertionError("no intermediate publication");
        var cuts = new TreeSet<Integer>(events);
        int previous = events.first();
        for (int event : events) {
            cuts.add(previous + (event - previous) / 2);
            if (previous < event) cuts.add(event - 1);
            previous = event;
        }
        var seen = new HashSet<Map<String, Long>>();
        for (int cut : cuts) {
            var now = at(cut, new TreeSet<>());
            covers(seen, now, cut);
            seen.addAll(now);
        }
        covers(seen, complete, 0);
    }

    private static void covers(Set<Map<String, Long>> earlier, Set<Map<String, Long>> later, int cut) {
        if (later.isEmpty()) throw new AssertionError("lost every choice " + cut);
        for (var old : earlier) {
            boolean covered = later.stream().anyMatch(bill -> bill.entrySet().stream().allMatch(e ->
                    e.getValue() <= old.getOrDefault(e.getKey(), 0L)));
            if (!covered) throw new AssertionError("cut " + cut + " lost " + old);
        }
    }
}
