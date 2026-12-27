// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;

/** Cut after the per-key comparison and before merging optional alternatives. */
public final class CatalystSelectionCutTest {
    private static GraphRecipe<String> row(String name, long raw, boolean growth) {
        var slots = new ArrayList<GraphRecipe.Slot<String>>();
        if (growth) slots.add(new GraphRecipe.Slot<>("C",1));
        slots.add(new GraphRecipe.Slot<>("R",raw));
        return new GraphRecipe<>(name,name,slots,Map.of("C",growth ? 2L : 1L));
    }

    private static void probe(String test) {
        boolean next = test.endsWith("Next");
        String mode = next ? test.substring(0,test.length()-4) : test;
        boolean fixed = mode.startsWith("growth");
        boolean reverse = mode.equals("reverse");
        boolean before = mode.equals("before");
        boolean cancelled = mode.equals("cancel");
        boolean complete = mode.endsWith("Control");
        var original = new GraphCompiler<>(List.of(row("grow",1,true)));
        var stock = fixed ? Map.of("C",1L,"R",80L) : Map.<String,Long>of();
        var budget = new PlanningBudget(0,1_000_000,1_000_000,8192,64L<<20,() -> false,System::nanoTime,next);
        var children = new ArrayList<GraphPlanningWork<String>>();
        var owner = new CatalystPlanningWork<String>(new CatalystPolicy(16,10),budget,policy -> {
            // The default growth probe uses exactly one compiler, stock and request.
            // Controlled public-factory inputs vary the available supplier, preserving
            // the target, stock and amount. No cross-trial negative proof is used.
            boolean expensive = (policy.maxExtraCopies()>0) != reverse;
            var compiler = fixed ? original : new GraphCompiler<>(List.of(row(expensive ? "bulk" : "lean",expensive ? 3 : 1,false)));
            var child = new GraphPlanningWork<>(compiler,"C",fixed ? 100 : 1,stock,true,true,budget).catalysts(policy);
            children.add(child);
            return child;
        });
        try {
            while (!owner.step()) {
                if (children.size()==2 && (before || budget.diagnostics().contains("attempt=2; extra=0;"))) {
                    var old = children.get(0).result();
                    var current = before ? null : children.get(1).result();
                    System.out.println(test+" prior="+old.missingExact()+" current="+(current==null ? "open" : current.missingExact()));
                    if (cancelled) budget.cancel();
                    GraphPlan<String> answer;
                    if (complete) {
                        while (!owner.step()) {}
                        answer=owner.result();
                    } else answer=owner.limited(new PlanningBudget.Exhausted(PlanningBudget.Limit.SEARCH_LIMIT));
                    if (cancelled) throw new AssertionError("lost cancellation");
                    var expected=fixed ? BigInteger.valueOf(20) : BigInteger.valueOf(before ? 3 : 1);
                    System.out.println("answer="+answer.missingExact()+" result="+answer.result()+" work="+budget.nodes());
                    if (!answer.missingExact().equals(Map.of("R",expected)) || answer.feasible())
                        throw new AssertionError("lost verified per-key minimum");
                    if (answer.amount()!=(fixed ? 100 : 1) || !answer.target().equals("C")) throw new AssertionError("wrong order");
                    PlanVerifier.verify(answer.fundedForVerification());
                    return;
                }
            }
            throw new AssertionError("no catalyst comparison: "+budget.diagnostics());
        } catch (CancellationException cancel) {
            if (!cancelled) throw cancel;
        } finally {
            owner.close();
            if (budget.reservedBytes()!=0) throw new AssertionError("retained bytes after close");
        }
    }

    public static void main(String[] args) {
        if (args.length==0) args=new String[]{"growth","growthControl","cut","normalControl","before","cancel","reverse"};
        for (String id : args) probe(id);
    }
}
