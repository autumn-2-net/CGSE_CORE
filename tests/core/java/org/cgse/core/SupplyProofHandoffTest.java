// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;

/** A proof visible at interruption must survive normal retirement of a split-only arm. */
public final class SupplyProofHandoffTest {
    private static GraphRecipe<String> rule(String id,Map<String,Long> inputs,Map<String,Long> outputs) {
        return new GraphRecipe<>(id,id,inputs.entrySet().stream().sorted(Map.Entry.comparingByKey())
                .map(e -> new GraphRecipe.Slot<>(e.getKey(),e.getValue())).toList(),outputs);
    }

    private static Object read(Object owner, String key) throws Exception {
        var f=owner.getClass().getDeclaredField(key);
        f.setAccessible(true);
        return f.get(owner);
    }

    private static void start(GraphPlanningWork<String> owner) throws Exception {
        var balance=GraphPlanningWork.class.getDeclaredMethod("startBalance",int.class);
        balance.setAccessible(true);
        if (!Boolean.TRUE.equals(balance.invoke(owner,31))) throw new AssertionError("Balance not admitted");
        var supply=GraphPlanningWork.class.getDeclaredMethod("startSupplySearch",boolean.class);
        supply.setAccessible(true);
        supply.invoke(owner,true);
    }

    @SuppressWarnings("unchecked")
    private static void run(String mode, boolean clock) throws Exception {
        boolean natural=mode.startsWith("natural");
        boolean before=mode.endsWith("Before");
        boolean drain=mode.endsWith("Full");
        boolean memory=mode.endsWith("Memory");
        var recipes=natural ? List.of(
                rule("cycle",Map.of("S",1L,"L",1L),Map.of("A",1L,"S",1L)),
                rule("ordinary",Map.of("Q",1L),Map.of("A",1L)),
                rule("alternate",Map.of("Z",1L),Map.of("A",1L)),
                rule("finish",Map.of("A",1L,"R",3L),Map.of("G",1L))) :
                List.of(rule("finish",Map.of("R",3L),Map.of("G",1L)));
        var armed=new java.util.concurrent.atomic.AtomicBoolean();
        var b=new PlanningBudget(60_000,2_000_000,2_000_000,8192,64L<<20,()->false,()->{
            if (armed.compareAndSet(true,false)) throw new IllegalStateException("post-certificate clock");
            return 0L;
        },true);
        var stock=natural ? Map.of("S",1L,"G",1L,"R",1L) : Map.of("R",1L);
        var work=new GraphPlanningWork<>(new GraphCompiler<>(recipes),"G",2,stock,false,true,b);
        try {
            // The isolated version selects only an actual solver arm, never a
            // constructed state, proof, inventory or result of that arm.
            if (!natural) start(work);
            CountSupplySearch<String> child=null;
            boolean done=false;
            long proofAt=-1;
            while (!done) {
                var active=(CountSupplySearch<String>)read(work,"supplySearch");
                if (active!=null) child=active;
                if (child!=null && child.blocked() && proofAt<0) proofAt=b.nodes();
                if (proofAt>=0 && !drain && (before || active==null)) break;
                done=work.step();
            }
            if (child==null || !child.blocked()) throw new AssertionError("No child proof " + b.diagnostics());
            if (proofAt<0) proofAt=b.nodes();
            var limit=memory ? PlanningBudget.Limit.MEMORY_LIMIT : PlanningBudget.Limit.SEARCH_LIMIT;
            if (!done && clock) {
                armed.set(true);
                done=work.step();
                if(!done || armed.get()) throw new AssertionError("Missed supply receipt");
            } else if(!done && !memory) b.charge(b.remainingWork());
            long at=b.nodes();
            var p=done ? work.result() : work.limited(new PlanningBudget.Exhausted(limit));
            // Every G requires a finish, so two G require six R and only one
            // exists. No recipe produces R. The paid word, if present, is
            // independent of that contradiction.
            if (p.feasible() || p.conditionalPreview() || !work.originalProofComplete() || b.nodes()!=at)
                throw new AssertionError("Lost inventory proof");
            if (p.missingExact().isEmpty()) {
                if (p.result()!=GraphPlan.Result.INFEASIBLE) throw new AssertionError("Wrong status "+p.result());
            } else {
                PlanVerifier.verify(p.fundedForVerification());
                if (p.missing().getOrDefault("R",0L)<5L) throw new AssertionError("R underfunded");
            }
        } finally {
            work.close();
            if (b.reservedBytes()!=0) throw new AssertionError("Leak "+b.reservedBytes());
        }
    }

    public static void main(String[] args) throws Exception {
        if(args.length==0) args="splitBefore splitAfter splitMemory naturalBefore naturalAfter naturalMemory naturalFull".split(" ");
        for (var mode:args) {
            run(mode, false);
            if (!mode.endsWith("Memory") && !mode.endsWith("Full")) run(mode, true);
        }
    }
}
