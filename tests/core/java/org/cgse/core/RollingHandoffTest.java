// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;
import java.util.concurrent.CancellationException;

/** Real package handoff. An accepted pair of intermediate bills is followed by the first fully expanded bill. */
public final class RollingHandoffTest {
    private static GraphRecipe<String> recipe(String id, String in, String out) {
        return new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>(in, 1L)), Map.of(out, 1L));
    }
    private static final List<GraphRecipe<String>> ALL = List.of(recipe("finishA", "A", "G"),
            recipe("finishB", "B", "G"), recipe("makeA", "X", "A"), recipe("makeB", "Y", "B"));

    private static GraphPlan<String> bill(GraphRecipe<String> r) {
        return new GraphPlan<>("G", 1L, false, new PlanStep.Batch(r.id(),1L),Map.of(r.id(),r),
                r.inputs(),Map.of(),r.inputs(),GraphPlan.Result.INCOMPLETE_MODEL,0,0);
    }

    private static Set<String> checked(GraphPlan<String> plan, GraphCompiler<String> compiler) {
        var keys = new LinkedHashSet<String>();
        var budget = new PlanningBudget(0,100_000,8L<<20,()->false,System::nanoTime);
        var check = new RefillWitnessCheck<>(compiler,Map.of(),Set.of(),Map.of(),Set.of(),true,budget);
        var all = new ArrayList<>(List.of(plan));
        all.addAll(plan.alternatives());
        for (var p : all) {
            PlanVerifier.verify(p.fundedForVerification());
            if (p != plan && !p.alternatives().isEmpty() || !PlanRetention.preview(p) ||
                    p.missingExact().size()!=1 || !p.missingExact().equals(p.initialExact()) ||
                    !keys.add(p.missing().keySet().iterator().next()))
                throw new AssertionError("shape " + keys);
            try {
                while(!check.step(p)) {}
                if(!check.accepted() || !check.netProduction(p)) throw new AssertionError("not paid " + p.missing());
            } finally { check.reset(); }
        }
        if (budget.reservedBytes()!=0) throw new AssertionError("validation leak");
        return keys;
    }

    private static void run(String mode) {
        var compiler = new GraphCompiler<>(ALL);
        boolean[] stop = {false};
        var b = new PlanningBudget(1000,1_000_000,1_000_000,8192,16L<<20,()->false,
                ()->stop[0]?2_000_000_000L:0L,mode.endsWith("Next"));
        var first = bill(ALL.get(0)); var other = bill(ALL.get(1));
        checked(first,compiler);
        GraphPlan<String> original;
        try (var paid = new RefillPublication<>(first,other,b).recheck(
                new RefillWitnessCheck<>(compiler,Map.of(),Set.of(),Map.of(),Set.of(),true,b))) {
            while (!paid.step()) {}
            original=paid.result();
        }
        var prior=checked(original,compiler);
        if(!prior.equals(Set.of("A","B"))) throw new AssertionError("initial trades " + prior);
        GraphPlan<String> answer;
        long promotion=-1;
        boolean cancelled=false;
        try (var order=new RefillProducerOrder<>(compiler,original.missingExact().keySet(),Set.of(),Set.of(),b)) {
            while(!order.step()) {}
            try (var search=new RefillPlanningSearch<>(compiler,original,order,Map.of(),Set.of(),
                    Set.of(),true,false,b).retainTrades(true)) {
                try {
                    while (!search.step()) {
                        if (promotion>=0 || !Collections.disjoint(search.result().missing().keySet(),prior)) continue;
                        promotion=b.nodes();
                        if (mode.startsWith("yield")) break;
                        if (mode.startsWith("cut")) stop[0]=true;
                        if (mode.startsWith("cancel")) b.cancel();
                    }
                } catch (CancellationException signal) {
                    if(!mode.startsWith("cancel")) throw signal;
                    cancelled=true;
                }
                answer=search.result();
            }
        }
        if (b.reservedBytes()!=0) throw new AssertionError("search leak " + b.reservedBytes());
        if (promotion < 0) throw new AssertionError("No paid promotion during comparison");
        var rows=checked(answer,compiler);
        System.out.println(mode+" promotion="+promotion+" work="+b.nodes()+" prior="+prior+" final="+rows+
                " leader="+answer.missing()+" cancelled="+cancelled);
        if (mode.startsWith("cancel")) {
            if (promotion>=0 && !cancelled) throw new AssertionError("swallowed cancellation");
            return;
        }
        if (!rows.containsAll(prior) || Collections.disjoint(rows,Set.of("X","Y")))
            throw new AssertionError("lost already replayed option " + rows);
    }

    public static void main(String[] args) {
        for (String mode : args.length==0 ? "whole wholeNext yield yieldNext cut cutNext cancel cancelNext".split(" ") : args)
            run(mode);
    }
}
