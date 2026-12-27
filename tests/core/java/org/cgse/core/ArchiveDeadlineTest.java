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

    private static Set<Map<String,Long>> at(long cut,boolean next) {
        boolean[] elapsed={false};
        boolean[] view={false};
        var b=new PlanningBudget(1000,2_000_000,2_000_000,8192,64L<<20,
                ()->false,()->{
                    if (!elapsed[0]) return 0L;
                    for (var frame : Thread.currentThread().getStackTrace()) {
                        if(frame.getClassName().equals(RefillBoundaryDiagnostics.class.getName()) ||
                                frame.getClassName().startsWith(RefillBoundaryDiagnostics.class.getName()+"$")) view[0]=true;
                    }
                    return 2_000_000_000L;
                },next);
        var w=new GraphPlanningWork<>(new GraphCompiler<>(CATALOG),"G",1,Map.of(),false,true,b)
                .catalysts(CatalystPolicy.MINIMAL);
        try {
            GraphPlan<String> p;
            boolean stopped=false;
            long expiredAt = -1;
            try {
                while(!w.step()) if (!elapsed[0] && b.nodes()>=cut) { expiredAt = b.nodes(); elapsed[0]=true; }
                p=w.result();
            } catch(PlanningBudget.Exhausted ex) {
                if(ex.limit()!=PlanningBudget.Limit.TIMEOUT || !elapsed[0]) throw ex;
                long before=b.nodes();
                p=w.limited(ex);
                if(before!=b.nodes()) throw new AssertionError("Spent work after deadline");
                stopped=true;
            }
            if (elapsed[0] && b.lastObservedLimit()==PlanningBudget.Limit.TIMEOUT
                    && w.domainStop()==PlanningBudget.Limit.TIMEOUT) stopped=true;
            if(elapsed[0] && !stopped && !(view[0] && w.domainStop()==null &&
                    b.lastObservedLimit()==PlanningBudget.Limit.TIMEOUT && expiredAt==b.nodes()))
                throw new AssertionError("Unobserved deadline "+cut+" "+w.domainStop()+" "+view[0]+" "+expiredAt+" "+b.nodes());
            if(w.result()!=p || !w.step() || w.result()!=p) throw new AssertionError("Receipt changed");
            var rows=new ArrayList<GraphPlan<String>>();
            rows.add(p); rows.addAll(p.alternatives());
            var seen=new LinkedHashSet<Map<String,Long>>();
            for(var q:rows) {
                if(!PlanRetention.preview(q) || q.feasible() || !q.missingExact().equals(q.initialExact())
                        || !q.target().equals("G") || q.amount()!=1 || !q.seeds().isEmpty()
                        || !w.originalProofComplete() && !q.conditionalPreview()
                        || !seen.add(q.missing()) || q!=p && !q.alternatives().isEmpty())
                    throw new AssertionError("Scope, duplicate or proof error "+q.result()+" "+q.missing());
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

    private static void scope(boolean next) {
        // Stock B5 is sufficient for the full model. A reduced view with only finish cannot use it.
        for (boolean restricted : new boolean[]{false,true}) {
            var c=restricted?new GraphCompiler<>(List.of(CATALOG.get(2)),GraphMode.ACYCLIC,CATALOG):
                    new GraphCompiler<>(CATALOG);
            var b=new PlanningBudget(0,2_000_000,2_000_000,8192,64L<<20,()->false,System::nanoTime,next);
            var w=new GraphPlanningWork<>(c,"G",1,Map.of("B",5L),Set.of(),Map.of(),false,true,b,
                    restricted?GraphMode.ACYCLIC:GraphMode.FULL).catalysts(CatalystPolicy.MINIMAL);
            try {
                while (!w.step()) {}
                var p=w.result();
                if(w.originalProofComplete()) throw new AssertionError("Transferred negative proof");
                if(restricted) {
                    if(!p.conditionalPreview() || !p.missing().equals(Map.of("A",10L)) || p.seedOptimality()!=null)
                        throw new AssertionError("Wrong status for a restricted graph");
                    PlanVerifier.verify(p.fundedForVerification());
                } else {
                    if(!p.feasible() || !p.missing().isEmpty()) throw new AssertionError("Missed B5 route");
                    PlanVerifier.verify(p);
                }
            } finally { w.close(); if(b.reservedBytes()!=0) throw new AssertionError("scope leak"); }
        }
    }

    private static void cancel(boolean next) {
        var b=new PlanningBudget(0,2_000_000,2_000_000,8192,64L<<20,()->false,System::nanoTime,next);
        var w=new GraphPlanningWork<>(new GraphCompiler<>(CATALOG),"G",1,Map.of(),false,true,b)
                .catalysts(CatalystPolicy.MINIMAL);
        try {
            while(!w.step() && b.nodes()<(next?9562:9551)) {}
            b.cancel();
            try { w.step(); throw new AssertionError("Cancelled request returned a paid bill"); }
            catch (java.util.concurrent.CancellationException expected) {
            }
        } finally { w.close(); if(b.reservedBytes()!=0) throw new AssertionError("cancel leak"); }
    }

    private static void run(String mode) {
        boolean next=mode.endsWith("Next");
        if(mode.startsWith("scope")) { scope(next); return; }
        if(mode.startsWith("cancel")) { cancel(next); return; }
        long offset=next?11:0;
        var previous=new LinkedHashSet<Map<String,Long>>();
        var lost=new ArrayList<String>();
        for(long edge:new long[]{2444,2560,2610,3100,4200,4450,9402,9542,9551,9599,9754,2_000_000}) {
            var now=at(edge+offset,next);
            for(var old:previous) {
                boolean covered=now.stream().anyMatch(bill -> bill.entrySet().stream().allMatch(e->
                        e.getValue()<=old.getOrDefault(e.getKey(),0L)));
                if(!covered) lost.add("cut "+(edge+offset)+" lost "+old);
            }
            previous.addAll(now);
        }
        if(!lost.isEmpty()) throw new AssertionError(lost);
    }

    public static void main(String[] args) {
        for(String mode:args.length==0?"scope scopeNext cancel cancelNext graph graphNext".split(" "):args) run(mode);
    }
}
