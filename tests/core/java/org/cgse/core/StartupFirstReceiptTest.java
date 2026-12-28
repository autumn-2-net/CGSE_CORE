// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;

import static org.cgse.core.CapturedRecipe.*;

/** The delivered word spends one A. Check the unused startup network, including
 * a symbolic choice of B quantities. Neither its physical binding nor a witness for the
 * productive cases is supplied to the verifier. */
public final class StartupFirstReceiptTest {
    private static final int A = 1, B = 2, C = 3, RAW = 4, T = 5;

    private static GraphRecipe<Integer> unit(String id, int from, int to, long n) {
        return new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>(from, 1L, 0)), Map.of(to, n));
    }

    private static final GraphRecipe<Integer> MAKE = unit("make", A, T, 1);
    private static final GraphRecipe<Integer> MOVE = unit("bc", B, C, 1);

    private static CapturedCatalog.Entry<Integer> capture(GraphRecipe<Integer> row, boolean bypass) {
        var slots = new ArrayList<Input<Integer>>();
        for (var input : row.slots()) {
            var part = new Candidate<>(new Amount<>(input.key(), input.amount()), null,
                    input.configuration(), input.reusable());
            var choices = !row.id().equals("bc") ? List.of(part) : List.of(part,
                    new Candidate<>(new Amount<>(bypass ? RAW : B, bypass ? 1L : input.amount() + 1L), null,
                            !bypass && input.configuration()));
            slots.add(new Input<>(1, choices, InputMode.INDIVISIBLE));
        }
        var outputs = row.executionOutputs().entrySet().stream()
                .map(out -> new Amount<>(out.getKey(), out.getValue())).toList();
        return new CapturedCatalog.Entry<>(row.id(), row.binding(), new CapturedRecipe<>(slots, outputs, true, false));
    }

    private static void check(String label, List<GraphRecipe<Integer>> rows, long stock, boolean allow) {
        var b = new PlanningBudget(0, 100_000, 16L << 20, () -> false, System::nanoTime);
        var inventory = Map.of(A, stock, RAW, 8L);
        try (var guard = new SeedStartupGuard<>(rows, SequenceSummary.recipe(MAKE),
                inventory, Map.of(), Set.of(), T, 1, b)) {
            while (!guard.step()) {}
            if (guard.lost().isEmpty() != allow) throw new AssertionError(label + " fixed " + guard.lost());
        }
        var make = new GraphRecipe<>("make#0", "make", MAKE.slots(), MAKE.outputs());
        var word = new GraphPlan<>(T, 1, true, new PlanStep.Batch(make.id(), 1), Map.of(make.id(), make),
                Map.of(A, 1L), Map.of(), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
        PlanVerifier.verify(word);
        for (boolean bypass : new boolean[]{false, true}) {
            var entries = new ArrayList<CapturedCatalog.Entry<Integer>>();
            var producers = new LinkedHashMap<Integer, List<Integer>>();
            for (var row : rows) {
                for (int out : row.executionOutputs().keySet())
                    producers.computeIfAbsent(out, k -> new ArrayList<>()).add(entries.size());
                entries.add(capture(row, bypass));
            }
            try (var guard = new CapturedStartupVerification<>(entries, producers, word, inventory, Set.of(), b, false)) {
                while (!guard.step()) {}
                if (guard.accepted() != (allow || bypass))
                    throw new AssertionError(label + " symbolic, raw bypass=" + bypass);
            }
        }
        if (b.reservedBytes() != 0) throw new AssertionError(label + " leaked account");
    }

    public static void main(String[] args) {
        for (boolean reverse : new boolean[]{false, true}) {
            for (String label : List.of("join", "self", "return", "read", "push", "control", "passive",
                    "loss", "neutralBonus", "duplicate", "perPush", "frontFee", "middleFee")) {
                boolean passive = List.of("passive", "loss", "duplicate").contains(label);
                boolean front = label.equals("frontFee");
                var input = new GraphRecipe.Slot<>(A, 1L, 0, label.equals("perPush") || front);
                var move = label.equals("middleFee") ? new GraphRecipe<>("bc", "bc",
                        List.of(new GraphRecipe.Slot<>(B, 1L, 0, true)), Map.of(C, 1L))
                        : passive ? new GraphRecipe<>("bc", "bc",
                        List.of(new GraphRecipe.Slot<>(B, 2L, 0)), Map.of(C, 1L)) : MOVE;
                var first = new GraphRecipe<>("ab", "ab", List.of(input), switch (label) {
                    case "loss" -> Map.of(B, 2L, 6, 1L);
                    case "passive", "duplicate" -> Map.of(B, 2L);
                    case "neutralBonus" -> Map.of(B, 1L, 6, 1L);
                    default -> Map.of(B, 1L);
                });
                boolean read = label.equals("read"), returned = label.equals("return");
                var ports = new ArrayList<>(List.of(new GraphRecipe.Slot<>(label.equals("self") || front ? A : B, 1L, 0),
                        new GraphRecipe.Slot<>(C, 1L, 1, read || label.equals("push"), read)));
                if (label.equals("control")) ports.add(new GraphRecipe.Slot<>(RAW, 1L, 2, true));
                var gain = new GraphRecipe<>("gain", "gain", ports, read || returned ? Map.of(A, 3L, C, 1L)
                        : Map.of(A, passive ? 1L : label.equals("neutralBonus") ? 2L : 3L));
                var rows = new ArrayList<>(List.of(MAKE, first, move, gain));
                if (label.equals("duplicate")) rows.add(unit("ab2", A, B, 2));
                if (reverse) Collections.reverse(rows);
                // One A cannot fund two conversions nor pay for its own
                // receipt. A returned C is needed before the first push.
                // A fixed fee can make both B in one push. It must still
                // be paid before a different lot can use the same token.
                // A -> 2B, 2B -> C, B+C -> A loses weighted material
                // (weights 7,3,5). A -> B+waste, B -> C, B+C -> 2A
                // instead emits waste forever from two A.
                check(label, rows, 2, passive || label.equals("perPush"));
                check(label, rows, 3, true);
            }
        }
        System.out.println("StartupFirstReceiptTest PASS");
    }
}
