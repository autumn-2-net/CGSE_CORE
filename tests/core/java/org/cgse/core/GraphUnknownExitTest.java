// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;

/** Inject inconclusive optional frontiers after the real first conditional bill.
 * No proof, receipt, stock analysis outcome or plan is injected. */
public final class GraphUnknownExitTest {
    private static Object field(Object owner, String name, Object... value) throws Exception {
        var f=owner.getClass().getDeclaredField(name);
        f.setAccessible(true);
        if (value.length!=0) f.set(owner,value[0]);
        return f.get(owner);
    }

    @SuppressWarnings("unchecked")
    private static void run(String mode) throws Exception {
        boolean assess = mode.startsWith("assess");
        boolean cancel = mode.endsWith("Cancel");
        boolean restricted = mode.endsWith("Dag");
        boolean noReceipt = mode.equals("empty");
        var b = new PlanningBudget(0,2_000_000,2_000_000,8192,64L << 20,()->false,System::nanoTime,false);
        var make = new GraphRecipe<>("make","make",List.of(new GraphRecipe.Slot<>("R",1)), Map.of("T",1L,"reserve",1L));
        var other = new GraphRecipe<>("other","other",List.of(new GraphRecipe.Slot<>("R",2)), Map.of("T",1L));
        var compiler = new GraphCompiler<>(assess ? List.of(make,other) : List.of(make));
        var stock = Map.of("R",1L);
        var seeds = Map.of("reserve",1L);
        var work = new GraphPlanningWork<>(compiler,"T",2,stock,Set.of(),seeds,true,true,b,
                restricted ? GraphMode.ACYCLIC : GraphMode.FULL).catalysts(CatalystPolicy.MINIMAL);
        try {
            GraphPlan<String> bill = null;
            if (noReceipt) {
                while (field(work,"candidate")==null)
                    if (work.step()) throw new AssertionError("No source phase");
            } else {
                while ((bill=(GraphPlan<String>)field(work,"positiveRefillVerified"))==null)
                    if (work.step()) throw new AssertionError("No conditional witness " + b.diagnostics());
                PlanVerifier.verify(bill.fundedForVerification());
                if (!bill.missingExact().equals(Map.of("R",BigInteger.ONE)) || !bill.conditionalPreview())
                    throw new AssertionError("Wrong first bill " + bill.missingExact());
            }
            if (work.originalProofComplete() || !((Collection<?>)field(work,"pending")).isEmpty())
                throw new AssertionError("Expected no more source assignments, no proof");
            // Inject only an early stop of the still-unresolved quantity/count
            // work. These two paths previously returned true before finishResult.
            if (assess) {
                field(work,"phase",9);
                field(work,"best",field(work,"candidate"));
                field(work,"missingAnalysis",new MissingStockAnalysis<>(compiler,"T",stock,Set.of(),seeds.keySet(),Set.of(),true,b));
            } else {
                field(work,"phase",0);
                if (mode.startsWith("truncated")) field(work,"frontierTruncated",true);
            }
            if (cancel) b.cancel();
            try {
                while (!work.step()) {}
            } catch (CancellationException expected) {
                if (!cancel) throw expected;
                return;
            }
            if (cancel || work.originalProofComplete()) throw new AssertionError("Cancellation or proof confused");
            var p=work.result();
            System.out.println(mode+" result="+p.result()+" bill="+p.missingExact()+" detail="+b.failureDetail());
            if (noReceipt) {
                if (p.result()!=GraphPlan.Result.UNKNOWN || !p.missingExact().isEmpty())
                    throw new AssertionError("Invented result");
            } else {
                if (!p.conditionalPreview() || !p.missingExact().equals(bill.missingExact()) ||
                        !p.patternTimesExact().equals(bill.patternTimesExact()) || !p.seeds().equals(seeds))
                    throw new AssertionError("Independent conditional bill discarded");
                PlanVerifier.verify(p.fundedForVerification());
            }
        } finally {
            work.close();
            if (b.reservedBytes()!=0) throw new AssertionError("Leaked "+b.reservedBytes());
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length==0) args="empty source sourceDag truncated assess sourceCancel assessCancel".split(" ");
        for (var mode:args) run(mode);
    }
}
