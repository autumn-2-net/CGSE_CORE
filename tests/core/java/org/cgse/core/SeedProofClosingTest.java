// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;

/** A certificate for optimal startup quantities is neither available before the final
 * interval closes nor dependent on an extra poll once it has closed. */
public final class SeedProofClosingTest {
    private static final Map<String, Long> STOCK = Map.of("A", 8L);
    private static final GraphRecipe<String> RULE = new GraphRecipe<>("r", "r",
            List.of(new GraphRecipe.Slot<>("A", 8), new GraphRecipe.Slot<>("R", 1)), Map.of("T", 1L, "A", 8L));

    private enum Order { DIRECT, FIXED, CONVERSION, PAIR }
    private record Milestones(long beforeBound, long bound, long complete) {}

    private static SeedOptimization<String> search(PlanningBudget b, Order order) {
        if (order == Order.PAIR) {
            var seeds = Map.of("A", 8L, "B", 4L);
            var make = new GraphRecipe<>("make", "make", List.of(new GraphRecipe.Slot<>("A", 8),
                    new GraphRecipe.Slot<>("B", 4), new GraphRecipe.Slot<>("R", 1)),
                    Map.of("A", 8L, "B", 4L, "T", 1L));
            var original = new GraphPlan<>("T", 1, true, new PlanStep.Batch("make", 1), Map.of("make", make),
                    make.inputs(), seeds, Map.of("R", 1L), PlanningStatus.refill(false), 0, 0);
            PlanVerifier.verify(original.fundedForVerification());
            return new SeedOptimization<>(new GraphCompiler<>(List.of(make)), original, seeds, Map.of(),
                    Set.of(), Set.of(), true, b);
        }
        if (order == Order.CONVERSION) {
            // A single A unlocks B in a monotone support relaxation, but
            // the conserved A+B total must reach eight to fire the press.
            var convert = new GraphRecipe<>("c", "c",
                    List.of(new GraphRecipe.Slot<>("A", 1)), Map.of("B", 1L));
            var press = new GraphRecipe<>("p", "p",
                    List.of(new GraphRecipe.Slot<>("B", 8), new GraphRecipe.Slot<>("R", 1)), RULE.outputs());
            var word = new PlanStep.Sequence(List.of(new PlanStep.Batch("c", 8), new PlanStep.Batch("p", 1)));
            var p = new GraphPlan<>("T", 1, true, word, Map.of("c", convert, "p", press), RULE.inputs(), STOCK,
                    RULE.inputs(), PlanningStatus.refill(false), 0, 0);
            PlanVerifier.verify(p.fundedForVerification());
            return new SeedOptimization<>(new GraphCompiler<>(List.of(convert, press)), p, Map.of(), Map.of(),
                    Set.of(), Set.of(), true, b);
        }
        var p = new GraphPlan<>("T", 1, true, new PlanStep.Batch("r", 1),
                Map.of("r", RULE), RULE.inputs(), STOCK, Map.of("R", 1L), PlanningStatus.refill(false), 0, 0);
        PlanVerifier.verify(p.fundedForVerification());
        return new SeedOptimization<>(new GraphCompiler<>(List.of(RULE)), p, STOCK, order == Order.FIXED ? STOCK : Map.of(), Set.of(), Set.of(), true, b);
    }

    private static void replay(Order order, SeedOptimization<String> search) {
        var plan = search.result();
        var proof = plan.seedOptimality();
        int types = order == Order.PAIR ? 2 : 1;
        boolean cardinality = proof != null && proof.cardinalityProven();
        boolean quantities = proof != null && proof.quantitiesParetoProven();
        if (search.lowerBound() > types || cardinality != search.cardinalityProven() ||
                quantities != search.amountsProven() || quantities && !cardinality)
            throw new AssertionError("wrong closure " + order + " " + proof);
        if (proof != null && (proof.types() != types || !proof.fundedPreview() ||
                proof.baseMaterialTradeoff() || cardinality != (proof.lowerTypeBound() == types)))
            throw new AssertionError("wrong evidence scope " + order + " " + proof);
        var bill = order == Order.CONVERSION ? RULE.inputs() : Map.of("R", 1L);
        if (plan.status().executable() || !plan.missing().equals(bill)) throw new AssertionError("unfunded stock");
        PlanVerifier.verify(plan.fundedForVerification());
    }

    // Observe the actual public evidence, including an incomplete cardinality
    // bound in the two-loan order. No numerical phase id or log entry is used.
    private static Milestones measure(Order order) {
        var budget = new PlanningBudget(0, 2_000_000, () -> false);
        try (var search = search(budget, order)) {
            if (search.amountsProven()) throw new AssertionError("unstarted quantity proof");
            long before = 0;
            long[] published = new long[2];
            search.publishTo(plan -> {
                var proof = plan.seedOptimality();
                if (proof == null) return;
                if (proof.cardinalityProven() && published[0] == 0) published[0] = budget.searchWork();
                if (proof.quantitiesParetoProven() && published[1] == 0) published[1] = budget.searchWork();
                replay(order, search);
            });
            boolean done;
            do {
                done = search.step();
                if (!search.cardinalityProven()) before = budget.searchWork();
                if (order == Order.PAIR && search.lowerBound() == 1 && search.cardinalityProven())
                    throw new AssertionError("one necessary type cannot prove a minimum of two");
            } while (!done);
            replay(order, search);
            if (published[0] == 0 || published[1] == 0 || !search.amountsProven())
                throw new AssertionError("missed optimum " + order);
            return new Milestones(before, published[0], published[1]);
        } finally {
            if (budget.reservedBytes() != 0) throw new AssertionError("measurement storage");
        }
    }

    private static void stop(Order order, Milestones measured, long work, boolean pressure) {
        var budget = new PlanningBudget(0, work, () -> false);
        long occupied = 0;
        boolean refused = false;
        try (var search = search(budget, order)) {
            try {
                boolean done;
                do {
                    if (pressure && occupied == 0 && budget.searchWork() >= measured.beforeBound()) {
                        occupied = budget.availableBytes();
                        budget.reserve(occupied);
                    }
                    done = search.step();
                } while (!done);
            } catch (PlanningBudget.Exhausted limit) {
                var expected = pressure ? PlanningStatus.Stop.MEMORY_LIMIT : PlanningStatus.Stop.SEARCH_LIMIT;
                if (limit.limit() != expected) throw limit;
                refused = true;
            } finally { budget.release(occupied); }
            replay(order, search);
            if (!pressure && (search.cardinalityProven() != (work >= measured.bound()) ||
                    search.amountsProven() != (work >= measured.complete())))
                throw new AssertionError("incorrect paid handoff " + order + " work=" + work + " " + measured);
            if (pressure && (occupied == 0 || !refused || !search.cardinalityProven()))
                throw new AssertionError("a later allocation discarded a proved lower bound");
        } finally {
            if (budget.reservedBytes() != 0) throw new AssertionError("limited search storage");
        }
    }

    public static void main(String[] args) {
        for (var order : Order.values()) {
            var measured = measure(order);
            for (long work : new long[]{1, Math.max(1, measured.bound() - 1), measured.bound(),
                    measured.complete() - 1, measured.complete()}) stop(order, measured, work, false);
            if (order == Order.DIRECT) stop(order, measured, 2_000_000, true);
            System.out.println(order + " " + measured);
        }
    }
}
