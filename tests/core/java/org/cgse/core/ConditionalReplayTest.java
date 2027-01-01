// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;

public final class ConditionalReplayTest {
    private static GraphRecipe<String> make(String id, Map<String, Long> inputs, Map<String, Long> outputs) {
        return new GraphRecipe<>(id, id, inputs.entrySet().stream().sorted(Map.Entry.comparingByKey())
                .map(e -> new GraphRecipe.Slot<>(e.getKey(), e.getValue())).toList(), outputs);
    }

    private static int complete(PlanningBudget b, int stop, BooleanSupplier step) {
        int steps = 0;
        do {
            if (steps++ == stop) {
                b.cancel();
                try { step.getAsBoolean(); throw new AssertionError("lost cancellation"); }
                catch (CancellationException expected) { return steps; }
            }
        } while (!step.getAsBoolean());
        if (stop >= 0) throw new AssertionError("inconsistent stage count");
        return steps;
    }

    private static int run(boolean trial, int stop) {
        var b = new PlanningBudget(0, 1_000_000, () -> false);
        int steps = 0;
        var stock = Map.of("A",1L);
        GraphPlan<String> held, answer;
        var published = new ArrayList<GraphPlan<String>>();
        if (trial) {
            var split = make("split", Map.of("A",1L,"ore",1L), Map.of("A",1L,"B",1L));
            var join = make("join", Map.of("B",1L), Map.of("C",1L));
            var finish = make("finish", Map.of("C",1L), Map.of("A",1L,"T",1L));
            var c = new GraphCompiler<>(List.of(split,join,finish));
            held = new GraphPlan<>("T",1,false,new PlanStep.Batch("finish",1),Map.of("finish",finish),
                    finish.inputs(),Map.of(),finish.inputs(),PlanningStatus.refill(false),0,0);
            PlanVerifier.verify(held.fundedForVerification());
            try (var work = new CountPayments<>(c,held,stock,Set.of(),Set.of(),true,false,b).publishTo(published::add)) {
                steps = complete(b, stop, work::step);
                answer = work.result();
            }
        } else {
            var cheap = make("cheap",Map.of("A",1L,"R",1L),Map.of("A",1L,"T",1L));
            var costly = make("costly",Map.of("A",1L,"R",2L),Map.of("A",1L,"T",1L));
            var bindings = new LinkedHashMap<String,GraphRecipe<String>>();
            bindings.put("cheap",cheap);
            bindings.put("costly",costly);
            held = new GraphPlan<>("T",1,true,new PlanStep.Batch("costly",1),bindings,
                    costly.inputs(),Map.of("A",1L),Map.of("R",2L),PlanningStatus.refill(false),0,0);
            PlanVerifier.verify(held.fundedForVerification());
            try (var work = RefillReschedulingTest.reopen(new GraphCompiler<>(List.copyOf(bindings.values())), held, stock, Set.of(), b)) {
                steps = complete(b, stop, work::step);
                answer = work.result();
            }
        }
        if (b.reservedBytes() != 0) throw new AssertionError("leak");
        // A previous solution from a different opening is untrusted.
        // Cancellation may precede its replay, but cannot erase an
        // already issued receipt or expose the original prematurely.
        if (trial) {
            if (published.isEmpty()) {
                if (stop < 0 || answer != null) throw new AssertionError("Unchecked payment escaped");
                return steps;
            }
            if (answer == null || !PlanRetention.sameWitness(answer, published.get(published.size() - 1)))
                throw new AssertionError("Lost issued payment");
            // T needs one C, which needs one B. The only primary
            // producer of B spends one ore and returns the borrowed A.
            // Hence these are exactly the three minimal external cuts.
            // Each is physical, and no one of them covers another.
            var cuts = Set.of(Map.of("ore", 1L), Map.of("B", 1L), Map.of("C", 1L));
            var previous = new HashSet<Map<String, Long>>();
            for (var receipt : published) {
                var retained = new HashSet<Map<String, Long>>();
                for (var p : OpeningLifecycle.options(receipt)) {
                    checkInvoice(p, stock);
                    if (p.status().executable() || p.amount() != 1 || !"T".equals(p.target()) || !cuts.contains(p.missing()) ||
                            SequenceSummary.of(p.steps(), p.recipes()).delta("T").signum() <= 0)
                        throw new AssertionError("mispriced purchase " + p.missing());
                    retained.add(p.missing());
                }
                if (!retained.containsAll(previous)) throw new AssertionError("lost an incomparable invoice");
                previous = retained;
            }
            if (!previous.contains(answer.missing()) || stop < 0 &&
                    (!previous.equals(cuts) || !answer.missing().equals(Map.of("ore", 1L))))
                throw new AssertionError("missing a choice or wrong raw primary " + answer.missing());
        } else if (answer.status().executable() || !answer.missing().equals(Map.of("R", 1L)) &&
                !(stop >= 0 && answer.missing().equals(held.missing()))) throw new AssertionError("wrong primary");
        checkInvoice(answer, stock);
        return steps;
    }

    private static void checkInvoice(GraphPlan<String> answer, Map<String,Long> stock) {
        // Rebuild the exact invoice from the retained word and real stock.
        PlanVerifier.verify(answer.fundedForVerification());
        var invoice = new HashMap<String,Long>();
        answer.initial().forEach((key, value) -> {
            long gap = value - stock.getOrDefault(key, 0L);
            if (gap > 0) invoice.put(key, gap);
        });
        if (!invoice.equals(answer.missing())) throw new AssertionError("unfunded proposal");
    }

    public static void main(String[] args) {
        for (boolean boundary : List.of(false, true)) {
            int steps = run(boundary, -1);
            for (int i = 0; i < steps; i++) run(boundary, i);
            System.out.println("boundary=" + boundary + " interruptions=" + steps);
        }
    }
}
