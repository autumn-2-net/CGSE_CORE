// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;
import java.util.concurrent.atomic.AtomicLong;

/** The first boundary is already ranked when older alternatives are revisited. */
public final class BoundaryCheckpointTest {
    private static GraphRecipe<String> make(String id, Map<String,Long> input, Map<String,Long> output) {
        return new GraphRecipe<>(id, id, input.entrySet().stream().sorted(Map.Entry.comparingByKey())
                .map(e -> new GraphRecipe.Slot<>(e.getKey(),e.getValue())).toList(), output);
    }

    private static GraphPlan<String> old(GraphRecipe<String> r) {
        var x = new GraphPlan<>("T",1,false,new PlanStep.Batch(r.id(),1),Map.of(r.id(),r),
                r.inputs(),Map.of(),r.inputs(),GraphPlan.Result.MISSING_INPUT,0,0);
        PlanVerifier.verify(x.fundedForVerification());
        x.markNetProductionVerified();
        return x;
    }

    private static void run(String mode) throws Exception {
        var split = make("split",Map.of("A",1L,"ore",1L),Map.of("A",1L,"B",1L));
        var join = make("join",Map.of("B",1L),Map.of("C",1L));
        var finish = make("finish",Map.of("C",1L),Map.of("A",1L,"T",1L));
        var other = make("other",Map.of("B",2L),Map.of("T",1L));
        var compiler = new GraphCompiler<>(List.of(split,join,finish,other));
        var stock = Map.of("A",1L);
        var start = old(finish).withAlternatives(List.of(old(other)));
        var now = new AtomicLong();
        var b = new PlanningBudget(1,1_000_000,64L<<20,()->false,now::get);
        boolean early = mode.equals("early");
        boolean deadline = mode.equals("limit");
        GraphPlan<String> answer, observed = null;
        var field = RefillPlanningSearch.class.getDeclaredField("comparing");
        field.setAccessible(true);
        try (var order = new RefillProducerOrder<>(compiler,start.missing().keySet(),Set.of(),Set.of(),b)) {
            while (!order.step()) {}
            try (var work = new RefillPlanningSearch<>(compiler,start,order,stock,Set.of(),Set.of(),true,false,b)) {
                for (int i=0; !work.step(); i++) {
                    if (i>100_000) throw new AssertionError("loop");
                    var p = (RefillPublication<?>)field.get(work);
                    if (p==null) continue;
                    if (early) break;
                    if (observed==null && p.result().steps()!=start.steps()) {
                        @SuppressWarnings("unchecked") var x=(GraphPlan<String>)p.result();
                        observed=x;
                        PlanVerifier.verify(x.fundedForVerification());
                        if (mode.equals("pause")) break;
                        if (deadline) now.set(2_000_000);
                    }
                }
                answer=work.result();
            }
        }
        System.out.println(mode+" work="+b.nodes()+" child="+(observed==null ? "-" : observed.missing())+
                " result="+answer.missing()+" options="+answer.alternatives().size()+" live="+b.reservedBytes());
        if (b.reservedBytes()!=0) throw new AssertionError("leak");
        if (early) {
            if (answer.steps()!=start.steps() || answer.alternatives().size()!=1) throw new AssertionError("premature archive");
        } else if (observed==null || !observed.missing().containsKey("ore") || answer.steps()!=observed.steps() ||
                !answer.missing().equals(observed.missing())) throw new AssertionError("selected primary lost");
        PlanVerifier.verify(answer.fundedForVerification());
    }

    public static void main(String[] args) throws Exception {
        for (String mode: args.length==0 ? new String[]{"complete","early","pause","limit"} : args) run(mode);
    }
}
