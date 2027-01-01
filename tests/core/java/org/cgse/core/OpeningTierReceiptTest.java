// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** Stock exhaustion is a valid conclusion before a paid physical word exists. */
public final class OpeningTierReceiptTest {
    private static final Map<String, Long> STOCK = Map.of("tool", 1L, "R", 6L, "S", 9L);
    private static final Map<String, BigInteger> PRICE = Map.of("R", BigInteger.ONE, "S", BigInteger.TWO);

    private static GraphRecipe<String> rule(String id, Map<String, Long> input, Map<String, Long> output) {
        var slots = new ArrayList<GraphRecipe.Slot<String>>();
        input.entrySet().stream().sorted(Map.Entry.comparingByKey()).forEach(e ->
                slots.add(new GraphRecipe.Slot<>(e.getKey(), e.getValue(), slots.size())));
        return new GraphRecipe<>(id, id, slots, output);
    }

    private static GraphCompiler<String> compiler() {
        // The tool supplies one T directly. One paid lot supplies the other three, then the tool drains.
        return new GraphCompiler<>(List.of(rule("drain", Map.of("tool", 1L), Map.of("T", 1L)),
                rule("use", Map.of("mid", 1L), Map.of("T", 1L)),
                rule("supply", Map.of("R", 7L, "S", 11L, "tool", 1L), Map.of("mid", 3L, "tool", 1L))));
    }

    private static void verify(GraphPlan<String> plan, GraphCompiler<String> compiler) {
        if (plan == null || plan.status().executable() || !plan.missingExact().equals(PRICE) ||
                !plan.patternTimesExact().equals(Map.of("drain", BigInteger.ONE, "use", BigInteger.valueOf(3),
                        "supply", BigInteger.ONE)))
            throw new AssertionError("Wrong physical lot " + (plan == null ? null : plan.missingExact()));
        PlanVerifier.verify(plan.fundedForVerification());
        PlanVerifier.verifyRuntimeInventory(plan.fundedForVerification());
        var b = TerminalBillHandoffTest.budget();
        var replay = new RefillWitnessCheck<>(compiler, STOCK, Set.of(), Map.of(), Set.of(), true, b);
        try {
            while (!replay.step(plan, true)) {}
            if (!replay.accepted()) throw new AssertionError("Invalid terminal receipt");
        } finally { replay.reset(); }
        if (b.reservedBytes() != 0) throw new AssertionError("Checker leak");
    }

    private static void frontier() {
        var compiler = compiler();
        var b = TerminalBillHandoffTest.budget();
        try (var search = CapturedStockFrontier.priced(compiler, "T", 4, STOCK, b)) {
            if (search == null || search.stockExhausted()) throw new AssertionError("Premature stock proof");
            while (!search.step()) {}
            if (!search.stockExhausted() || !search.refill().equals(PRICE))
                throw new AssertionError("Stock proof or exact physical price lost");
            var chosen = new LinkedHashMap<String, GraphRecipe<String>>();
            for (var edge : search.path()) {
                var recipe = compiler.catalog().get(edge.entry());
                chosen.put(recipe.id(), recipe);
            }
            try (var receipt = new AllocationSearch.Candidate<>(search.steps(), chosen, "T", 4, STOCK, Map.of(),
                    Set.of(), false, true, true, b, System.nanoTime()).startupCatalog(compiler.verificationCatalog(), Set.of())) {
                while (!receipt.step()) {}
                verify(receipt.plan, compiler);
            }
        }
        if (b.reservedBytes() != 0) throw new AssertionError("Frontier leak");
    }

    private enum Cut { BEFORE, PROOF, PAID, ADVANCED, COMPLETE }

    private static void run(Cut cut, boolean memory) {
        var compiler = compiler();
        var b = TerminalBillHandoffTest.budget();
        var work = new GraphPlanningWork<>(compiler, "T", 4, STOCK, false, true, b);
        try {
            while (!work.step()) {
                if (cut == Cut.COMPLETE) continue;
                var paid = work.latest().plan();
                if (cut == Cut.PROOF && !work.originalProofComplete()) continue;
                if (cut == Cut.PAID || cut == Cut.ADVANCED) {
                    if (paid == null) continue;
                    verify(paid, compiler);
                    if (cut == Cut.ADVANCED) work.step();
                } else if (paid != null) throw new AssertionError("Expected an unpaid cut");
                var plan = TerminalBillHandoffTest.cut(work, b, memory);
                if (cut == Cut.BEFORE) {
                    if (work.originalProofComplete() || !plan.missingExact().isEmpty() || plan.status().stop() != (memory ? PlanningStatus.Stop.MEMORY_LIMIT : PlanningStatus.Stop.SEARCH_LIMIT))
                        throw new AssertionError("Early interruption became a proof");
                } else {
                    if (!work.originalProofComplete()) throw new AssertionError("Lost zero-credit proof");
                    if (cut == Cut.PROOF) {
                        if (plan.status().proof() != PlanningStatus.Proof.INFEASIBLE || !plan.missingExact().isEmpty())
                            throw new AssertionError("A stock proof alone is not a physical bill");
                    } else verify(plan, compiler);
                }
                return;
            }
            if (cut != Cut.COMPLETE || !work.originalProofComplete()) throw new AssertionError("Missing receipt " + cut);
            verify(work.result(), compiler);
        } finally {
            work.close();
            if (b.reservedBytes() != 0) throw new AssertionError("Leaked opening workspace");
        }
    }

    public static void main(String[] args) {
        frontier();
        for (var cut : Cut.values()) {
            run(cut, false);
            if (cut != Cut.COMPLETE) run(cut, true);
        }
    }
}
