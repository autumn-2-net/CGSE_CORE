// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;
import java.math.BigInteger;

/** Distinguish the exhausted zero-credit frontier from its paid path and from a replayed bill. */
public final class OpeningTierReceiptTest {
    static Object read(Object owner,String field) throws Exception {
        var f=owner.getClass().getDeclaredField(field);
        f.setAccessible(true);
        return f.get(owner);
    }
    static GraphRecipe<String> rule(String id,Map<String,Long> input,Map<String,Long> output) {
        var slots=new ArrayList<GraphRecipe.Slot<String>>();
        input.entrySet().stream().sorted(Map.Entry.comparingByKey())
                .forEach(e->slots.add(new GraphRecipe.Slot<>(e.getKey(),e.getValue(),slots.size())));
        return new GraphRecipe<>(id,id,slots,output);
    }
    static PlanningBudget fresh() {
        return new PlanningBudget(0,1_000_000,1_000_000,8192,64L<<20,()->false,System::nanoTime,true);
    }
    static void check(GraphPlan<String> p, GraphCompiler<String> compiler, Map<String,Long> stock) {
        var expected=Map.of("R",BigInteger.ONE,"S",BigInteger.TWO);
        if(p==null || p.feasible() || !p.missingExact().equals(expected))
            throw new AssertionError("Not exactly one paid lot: "+(p==null?null:p.result()+" "+p.missingExact()));
        PlanVerifier.verify(p.fundedForVerification());
        PlanVerifier.verifyRuntimeInventory(p.fundedForVerification());
        var b=fresh();
        var replay=new RefillWitnessCheck<>(compiler,stock,Set.of(),Map.of(),Set.of(),true,b);
        try {
            while(!replay.step(p,true)) {}
            if(!replay.accepted()) throw new AssertionError("Invalid receipt");
        } finally { replay.reset(); }
        if(b.reservedBytes()!=0)throw new AssertionError("Checker leak");
    }
    @SuppressWarnings("unchecked")
    static void run(String mode) throws Exception {
        // One tool supplies 1T directly. At least one R7,S11 lot is necessary for the other 3T,
        // and the order supply, use×3, drain physically attains the exact lower bound.
        var recipes=List.of(rule("drain",Map.of("tool",1L),Map.of("T",1L)),
                rule("use",Map.of("mid",1L),Map.of("T",1L)),
                rule("supply",Map.of("R",7L,"S",11L,"tool",1L),Map.of("mid",3L,"tool",1L)));
        var stock=Map.of("tool",1L,"R",6L,"S",9L);
        var compiler=new GraphCompiler<>(recipes);
        var b=fresh();
        var work=new GraphPlanningWork<>(compiler,"T",4,stock,false,true,b);
        try {
            while(read(work,"opening")==null)
                if(work.step())throw new AssertionError("No priced opening "+b.diagnostics());
            var opening=(CapturedStockFrontier<String>)read(work,"opening");
            boolean before=mode.equals("before"), tier=mode.startsWith("tier"), child=mode.startsWith("child");
            if (!before) {
                while (!opening.stockExhausted()) {
                    if (work.step() || read(work,"opening")==null) throw new AssertionError("No zero-tier proof "+b.diagnostics());
                }
            }
            if (!before && !tier) {
                while (read(work,"openingPlan")==null) {
                    if(work.step() || read(work,"opening")==null)throw new AssertionError("No bill assembly");
                }
                if (child) {
                    var assembly=(AllocationSearch.Candidate<String>)read(work,"openingPlan");
                    while(!assembly.step()) {}
                    check(assembly.plan,compiler,stock);
                    if(!opening.refill().equals(assembly.plan.missingExact()))throw new AssertionError("Wrong frontier price");
                } else {
                    while (read(work,"opening")!=null)
                        if(work.step())throw new AssertionError("No owner checkpoint");
                }
            }
            boolean empty=opening.stockExhausted();
            if (before==empty) throw new AssertionError("Wrong observation point");
            GraphPlan<String> p;
            if (mode.equals("full")) {
                while(!work.step()) {}
                p=work.result();
            } else {
                boolean memory=mode.endsWith("Memory");
                if(!memory)b.charge(b.remainingWork());
                long beforeCut=b.nodes();
                p=work.limited(new PlanningBudget.Exhausted(memory?PlanningBudget.Limit.MEMORY_LIMIT:
                        PlanningBudget.Limit.SEARCH_LIMIT));
                if (b.nodes()!=beforeCut)throw new AssertionError("Uncharged resume");
            }
            if (before) {
                if(work.originalProofComplete() || p.result()!=GraphPlan.Result.SEARCH_LIMIT) throw new AssertionError("Premature proof");
            } else if(tier) {
                if(!work.originalProofComplete() || p.result()!=GraphPlan.Result.INFEASIBLE || !p.missingExact().isEmpty())
                    throw new AssertionError("Need only completed stock proof before physical replay");
            } else {
                check(p,compiler,stock);
                if (!work.originalProofComplete()) throw new AssertionError("Dropped zero-credit certificate");
            }
        } finally {
            work.close();
            if (b.reservedBytes()!=0) throw new AssertionError("Leaked "+b.reservedBytes());
        }
    }
    public static void main(String[] args)throws Exception {
        if(args.length==0) args="before tier tierMemory child childMemory owner full".split(" ");
        for (String mode:args)run(mode);
    }
}
