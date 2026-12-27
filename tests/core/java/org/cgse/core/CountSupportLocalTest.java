// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** Reach the support-arm quota by normal exploration, without spending or changing the account. */
public final class CountSupportLocalTest {
    private record Receipt(long preparation, long beforeLastArc, long throughLastArc) {}

    public static void main(String[] args) {
        for (String mode : args.length == 0 ? new String[]{"paid", "partial", "open", "openpartial"} : args) test(mode);
    }

    private static void test(String mode) {
        boolean open = mode.contains("open");
        var rules = new ArrayList<GraphRecipe<String>>();
        rules.add(new GraphRecipe<>("swap", "swap", List.of(new GraphRecipe.Slot<>("A", 1)), Map.of("B", 1L)));
        rules.add(new GraphRecipe<>("back", "back", List.of(new GraphRecipe.Slot<>("B", 1)), Map.of("A", 1L)));
        rules.add(new GraphRecipe<>("finish", "finish", List.of(new GraphRecipe.Slot<>("B", 1),
                new GraphRecipe.Slot<>("C", 1)), Map.of("T", 1L)));
        if (open) rules.add(new GraphRecipe<>("seed", "seed", List.of(new GraphRecipe.Slot<>("ore", 1)), Map.of("C", 1L)));
        // The chosen support has 25 markings A+B=24, C=0. Every path to T needs seed, if it exists.
        Receipt full = run(rules, 1_000_000, true);
        if (full.beforeLastArc < 512 || full.throughLastArc >= 16_384) throw new AssertionError("outside arm admission");
        boolean partial = mode.contains("partial");
        long work = partial ? full.beforeLastArc : full.throughLastArc;
        run(rules, full.preparation + work * 16, !partial);
    }

    private static Receipt run(List<GraphRecipe<String>> rules, long limit, boolean closed) {
        var b = new PlanningBudget(0, limit, 1_000_000, 0, 64L << 20, () -> false, System::nanoTime, true);
        var journal = new CountProof.Journal(4L << 20);
        b.proofJournal(journal);
        try (var m = RecipeCountModel.create(new GraphCompiler<>(rules), "T", 1, Map.of("A", 24L, "ore", 1L),
                Map.of(), Set.of(), Set.of(), false, b)) {
            BigInteger[] counts = m.recipes.stream().map(r -> r.id().equals("seed") ? BigInteger.ZERO : BigInteger.ONE)
                    .toArray(BigInteger[]::new);
            long from = b.searchWork(), beforeArc = -1, afterArc = -1;
            try (var arm = new CountSupportSearch<>(m, counts, b)) {
                boolean done;
                do {
                    long start = b.searchWork();
                    done = arm.step();
                    // A real arc scans at least one input. Empty cursor and iterator checks cost one.
                    if (b.searchWork() - start > 1) {
                        beforeArc = start - from;
                        afterArc = b.searchWork() - from;
                    }
                } while (!done);
                System.out.println("limit=" + limit + " preparation=" + from + " quota=" + (limit - from) / 16
                        + " before=" + beforeArc + " after=" + afterArc + " remaining=" + b.remainingWork() + " result=" + arm.result());
                if (b.remainingWork() <= 0) throw new AssertionError("not an arm-local limit");
                if (!closed) {
                    if (arm.result() != CountSupportSearch.Result.UNKNOWN || arm.cut() != null || !journal.executions().isEmpty())
                        throw new AssertionError("truncated original replay promoted");
                } else {
                    if (arm.result() != CountSupportSearch.Result.CLOSED || journal.executions().size() != 1 ||
                            ExecutionProof.verify(journal.executions().get(0), 1_000_000) != CountProof.Verdict.VERIFIED)
                        throw new AssertionError("completed original replay lost");
                    var outside = new HashMap<Integer, BigInteger>();
                    for (int i = 0; i < m.recipes.size(); i++) if (m.recipes.get(i).id().equals("seed")) outside.put(i, BigInteger.ONE.negate());
                    if (!arm.cut().terms().equals(outside) || !arm.cut().upper().equals(BigInteger.ONE.negate()))
                        throw new AssertionError("invalid certificate scope");
                }
                return new Receipt(from, beforeArc, afterArc);
            }
        } finally {
            if (b.reservedBytes() != 0) throw new AssertionError("leaked arm or model memory");
        }
    }
}
