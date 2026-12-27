// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.function.LongSupplier;

/** Stop after every material of two verified bills was examined, at the marker that commits the decision. */
public final class CatalystRefillCutTest {
    private static final class Gate implements LongSupplier {
        final boolean whole;
        int calls;
        boolean fired;
        PlanningBudget budget;
        Gate(boolean whole) { this.whole=whole; }
        @Override public long getAsLong() {
            if (!fired && budget!=null && budget.diagnostics().contains("attempt=2; extra=0;") &&
                    StackWalker.getInstance().walk(s->s.anyMatch(f->(f.getClassName().equals(RefillPreviewSelection.class.getName()) || f.getClassName().equals(RefillFrontier.Comparison.class.getName())) &&
                            f.getMethodName().equals("step")))) {
                calls++;
                if(!whole && calls==6) fired=true;
            }
            return fired ? 1_000_000_000L : 0L;
        }
    }
    private static GraphRecipe<String> row(String id,long amount,boolean growth) {
        var slots=new ArrayList<GraphRecipe.Slot<String>>();
        if(growth) slots.add(new GraphRecipe.Slot<>("C",1));
        slots.add(new GraphRecipe.Slot<>("R",amount));
        slots.add(new GraphRecipe.Slot<>("Q",amount));
        return new GraphRecipe<>(id,id,slots,Map.of("C",growth?2L:1L));
    }
    private static void replay(GraphPlan<String> p, Map<String,Long> stock) {
        PlanVerifier.verify(p.fundedForVerification());
        if (!p.target().equals("C") || p.feasible() || p.amount()!=(stock.isEmpty()?1:100))
            throw new AssertionError("wrong order");
        if(!p.missingExact().keySet().equals(Set.of("R","Q"))) throw new AssertionError(p.missingExact());
        for(var e:p.initialExact().entrySet())
            if (e.getValue().subtract(BigInteger.valueOf(stock.getOrDefault(e.getKey(),0L))).max(BigInteger.ZERO)
                    .compareTo(p.missingExact().getOrDefault(e.getKey(),BigInteger.ZERO))!=0)
                throw new AssertionError("missing mismatch "+p.missingExact()+" / "+p.initialExact());
    }
    private static void run(String mode) {
        boolean growth=mode.startsWith("growth"),reverse=mode.startsWith("reverse"),whole=mode.contains("Whole");
        var gate=new Gate(whole);
        var b=new PlanningBudget(1000,1_000_000,1_000_000,8192,64L<<20,()->false,gate,mode.endsWith("Next"));
        gate.budget=b;
        var shared=new GraphCompiler<>(List.of(row("grow",1,true)));
        var stock=growth?Map.of("C",1L,"R",80L,"Q",80L):Map.<String,Long>of();
        var trials=new ArrayList<GraphPlanningWork<String>>();
        var owner=new CatalystPlanningWork<String>(new CatalystPolicy(16,10),b,policy->{
            boolean expensive=(policy.maxExtraCopies()>0)!=reverse;
            // Same public-factory seam as CatalystSelectionCutTest, now with two raw materials.
            var compiler=growth?shared:new GraphCompiler<>(List.of(row(expensive?"bulk":"lean",expensive?3:1,false)));
            var child=new GraphPlanningWork<>(compiler,"C",growth?100:1,stock,true,true,b).catalysts(policy);
            trials.add(child);
            return child;
        });
        try {
            while(!owner.step()) {}
            if(trials.size()<2) throw new AssertionError("missing comparison "+b.diagnostics());
            var first=trials.get(0).result();
            var second=trials.get(1).result();
            var result=owner.result();
            System.out.println(mode+" checks="+gate.calls+" fired="+gate.fired+" first="+first.missingExact()+"/"+first.result()+
                    " second="+second.missingExact()+"/"+second.result()+" answer="+result.missingExact()+"/"+result.result());
            replay(first,stock); replay(second,stock); replay(result,stock);
            if(!whole && !gate.fired) throw new AssertionError("cut missed");
            var quantity=BigInteger.valueOf(growth?20:1);
            var expected=Map.of("R",quantity,"Q",quantity);
            if(!List.of(first.missingExact(),second.missingExact()).contains(expected))
                throw new AssertionError("no approved cheap receipt");
            if(!result.missingExact().equals(expected)) throw new AssertionError("cheaper verified bill lost");
        } finally {
            owner.close();
            if(b.reservedBytes()!=0) throw new AssertionError("held "+b.reservedBytes());
        }
    }
    public static void main(String[] args) {
        for(String mode:args.length==0?new String[]{"splitWhole","reverse","growthWhole","growth","split","splitNext","growthNext"}:args) run(mode);
    }
}
