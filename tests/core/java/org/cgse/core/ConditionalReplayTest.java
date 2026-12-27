// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;

public final class ConditionalReplayTest {
    private static GraphRecipe<String> make(String id, Map<String, Long> inputs, Map<String, Long> outputs) {
        return new GraphRecipe<>(id, id, inputs.entrySet().stream().sorted(Map.Entry.comparingByKey())
                .map(e -> new GraphRecipe.Slot<>(e.getKey(), e.getValue())).toList(), outputs);
    }

    private static void run(String mode) {
        boolean trial = mode.startsWith("boundary");
        boolean cancel = mode.endsWith("Cancel");
        boolean control = mode.endsWith("Base");
        var observed = new AtomicBoolean(false);
        var b = new PlanningBudget(0, 1_000_000, () -> {
            if (!observed.get()) {
                boolean inside = false, checked = false;
                for (var f : Thread.currentThread().getStackTrace()) {
                    if (f.getClassName().equals(PlanVerification.class.getName()) && f.getMethodName().equals("step")) checked = true;
                    if (f.getClassName().equals((trial ? RefillPublication.class : RefillRescheduling.class).getName())) inside = true;
                }
                if (inside && checked) observed.set(true);
            }
            return cancel && observed.get();
        });
        var stock = Map.of("A",1L);
        GraphPlan<String> held, answer;
        boolean cancelled = false;
        if (trial) {
            var split = make("split", Map.of("A",1L,"ore",1L), Map.of("A",1L,"B",1L));
            var join = make("join", Map.of("B",1L), Map.of("C",1L));
            var finish = make("finish", Map.of("C",1L), Map.of("A",1L,"T",1L));
            var c = new GraphCompiler<>(List.of(split,join,finish));
            held = new GraphPlan<>("T",1,false,new PlanStep.Batch("finish",1),Map.of("finish",finish),
                    finish.inputs(),Map.of(),finish.inputs(),GraphPlan.Result.MISSING_INPUT,0,0);
            PlanVerifier.verify(held.fundedForVerification());
            try (var order = new RefillProducerOrder<>(c,held.missing().keySet(),Set.of(),Set.of(),b)) {
                while (!order.step()) {}
                try (var work = new RefillPlanningSearch<>(c,held,order,stock,Set.of(),Set.of(),true,false,b)) {
                    try { while (!work.step()) {} }
                    catch(CancellationException ex) { if (!cancel) throw ex; cancelled = true; }
                    answer = work.result();
                }
            }
        } else {
            var cheap = make("cheap",Map.of("A",1L,"R",1L),Map.of("A",1L,"T",1L));
            var costly = make("costly",Map.of("A",1L,"R",2L),Map.of("A",1L,"T",1L));
            var bindings = new LinkedHashMap<String,GraphRecipe<String>>();
            bindings.put("cheap",cheap);
            bindings.put("costly",costly);
            held = new GraphPlan<>("T",1,true,new PlanStep.Batch("costly",1),bindings,
                    costly.inputs(),Map.of("A",1L),Map.of("R",2L),GraphPlan.Result.MISSING_INPUT,0,0);
            PlanVerifier.verify(held.fundedForVerification());
            try (var work = new RefillRescheduling<>(held,stock,Set.of(),true,false,b)) {
                try { while (!work.step()) {} }
                catch(CancellationException ex) { if (!cancel) throw ex; cancelled = true; }
                answer = work.result();
            }
        }
        System.out.println(mode + " work=" + b.nodes() + " observed=" + observed + " cancelled=" + cancelled +
                " result=" + answer.result() + " bill=" + answer.missing() + " live=" + b.reservedBytes());
        if (b.reservedBytes()!=0) throw new AssertionError("leak");
        if (!control && (!observed.get() || cancelled!=cancel)) throw new AssertionError("conditional proposal bypassed replay");
        var expected = cancel ? held.missing() : trial ? Map.of("ore",1L) : Map.of("R",1L);
        if (answer.feasible() || !answer.missing().equals(expected)) throw new AssertionError("wrong primary");
        PlanVerifier.verify(answer.fundedForVerification());
    }

    public static void main(String[] args) {
        for (String mode : args.length == 0 ? new String[]{"gapBase","gap","gapCancel","boundaryBase","boundary","boundaryCancel"} : args)
            run(mode);
    }
}
