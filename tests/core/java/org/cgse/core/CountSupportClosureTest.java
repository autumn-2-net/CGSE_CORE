// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import static java.math.BigInteger.*;

/** No random clocks. Stop precisely on the last original recipe transition, or one check earlier. */
public final class CountSupportClosureTest {
    private static GraphRecipe<String> recipe(String id, String key, Map<String, Long> outputs) {
        return new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>(key, 1)), outputs);
    }

    public static void main(String[] args) {
        for (String mode : args.length == 0 ? new String[]{"control", "paid", "partial",
                "opencontrol", "open", "openpartial"} : args) run(mode);
    }

    private static void run(String mode) {
        boolean open = mode.contains("open"), partial = mode.contains("partial"), control = mode.contains("control");
        var rules = new ArrayList<GraphRecipe<String>>();
        rules.add(recipe("start", "A", Map.of("B", 1L)));
        rules.add(recipe("finish", "B", Map.of("A", 1L, "T", 1L)));
        if (open) rules.add(recipe("seed", "ore", Map.of("A", 1L)));
        var b = new PlanningBudget(0, 1_000_000, 1_000_000, 0, 64L << 20, () -> false, System::nanoTime, true);
        var journal = new CountProof.Journal(4L << 20);
        b.proofJournal(journal);
        try (var model = RecipeCountModel.create(new GraphCompiler<>(rules), "T", 1, open ? Map.of("ore", 1L) : Map.of(),
                Map.of(), Set.of(), Set.of(), false, b)) {
            BigInteger[] selected = model.recipes.stream().map(r -> r.id().equals("seed") ? ZERO : ONE).toArray(BigInteger[]::new);
            try (var arm = open ? new CountSupportSearch<>(model, selected, b) : CountSupportSearch.allSources(model, b)) {
                // Two cold arcs in the selected support. End the state and pin its original-arc replay.
                for (int i = 0; i < 4; ++i) if (arm.step()) throw new AssertionError("fixture terminated early");
                // Material goal checks through T. Each cold transition pays its step and one input test.
                // An enabled seed pays step + test + debit + output. No other state is reachable under the support.
                long need = model.ids.get("T") + 1 + 2 * 2 + (open ? 4 : 0);
                if (!control) b.charge(b.remainingWork() - need + (partial ? 1 : 0));
                long from = b.searchWork();
                try {
                    while (!arm.step()) {}
                } catch (PlanningBudget.Exhausted exhausted) {
                    if (!partial) throw new AssertionError("lost final original arc after " + need + " paid checks", exhausted);
                }
                System.out.println(mode + " need=" + need + " spent=" + (b.searchWork() - from) + " result=" + arm.result());
                if (partial) {
                    if (arm.cut() != null || !journal.executions().isEmpty()) throw new AssertionError("premature proof");
                    return;
                }
                if (arm.result() != CountSupportSearch.Result.CLOSED || journal.executions().size() != 1 ||
                        ExecutionProof.verify(journal.executions().get(0), 1_000_000) != CountProof.Verdict.VERIFIED)
                    throw new AssertionError("missing closure");
                Map<Integer, BigInteger> exits = new HashMap<>();
                for (int i = 0; i < model.recipes.size(); i++) if (model.recipes.get(i).id().equals("seed")) exits.put(i, ONE.negate());
                if (!arm.cut().terms().equals(exits) || !arm.cut().upper().equals(ONE.negate()))
                    throw new AssertionError("support exit became a full-order proof");
            }
        } finally {
            if (b.reservedBytes() != 0) throw new AssertionError("leak " + b.reservedBytes());
        }
    }
}
