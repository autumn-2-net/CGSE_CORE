// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;

/** A count conflict must survive a local turn too short to initialize reachability. */
public final class CountTurnReachabilityTest {
    private static void check(boolean test, String message) {
        if (!test) throw new AssertionError(message);
    }

    private static void probe(int order, int working, long cap, int slice) {
        // P7 needs P0 and P2, P2 needs P0 and P1. Each build borrows W until erased.
        // Two tokens cannot start P2. With three: build 0,1,2, erase 1, build 7.
        int[][] predecessors = {{}, {}, {0, 1}, {0, 1, 2}, {1, 2, 3}, {0, 2}, {0, 2, 5}, {0, 2}};
        var stock = new LinkedHashMap<String, Long>();
        var recipes = new ArrayList<GraphRecipe<String>>();
        stock.put("F", 19L);
        for (int i = 0; i < predecessors.length; i++) {
            stock.put("OFF" + i, 1L);
            var in = new ArrayList<GraphRecipe.Slot<String>>();
            var out = new LinkedHashMap<String, Long>();
            in.add(new GraphRecipe.Slot<>("F", 1));
            in.add(new GraphRecipe.Slot<>("W", 1));
            in.add(new GraphRecipe.Slot<>("OFF" + i, 1));
            out.put("P" + i, 1L);
            for (int p : predecessors[i]) {
                in.add(new GraphRecipe.Slot<>("P" + p, 1));
                out.put("P" + p, 1L);
            }
            recipes.add(new GraphRecipe<>("build" + i, "build" + i, in, out));
            var refund = new LinkedHashMap<String, Long>();
            refund.put("OFF" + i, 1L);
            refund.put("W", 1L);
            recipes.add(new GraphRecipe<>("erase" + i, "erase" + i,
                    List.of(new GraphRecipe.Slot<>("F", 1), new GraphRecipe.Slot<>("P" + i, 1)), refund));
        }
        if (order >= 0) Collections.shuffle(recipes, new Random(order));
        stock.put("W", (long) working);
        var budget = new PlanningBudget(0, cap, 64L << 20, () -> false, System::nanoTime);
        var journal = new CountProof.Journal(4L << 20);
        budget.proofJournal(journal);
        try (var search = new IntegerCountSearch<>(new GraphCompiler<>(recipes), "P7", 1,
                stock, Map.of(), Set.of(), Set.of(), false, true, budget, 0)) {
            if (slice == 0) {
                while (!search.step()) {}
            } else {
                var queue = new AnytimeQueue(budget);
                queue.add(search, (long) slice * PlanningBudget.WORK_SCALE, 0);
                boolean done = false;
                while (!done) try (var visit = queue.select().begin()) {
                    do { done = search.step(); } while (!done && !visit.yielded());
                }
            }
            if (working == 2) {
                check(search.infeasible() && search.result() == null, "lost two-token contradiction");
                check(!journal.executions().isEmpty(), "missing execution certificate");
                for (var proof : journal.executions()) {
                    check(ExecutionProof.verify(proof, 1_000_000) == CountProof.Verdict.VERIFIED, "unverified proof");
                }
            } else {
                check(!search.infeasible() && search.result() != null && search.result().status().executable(), "lost P7");
                PlanVerifier.verify(search.result());
            }
        }
        check(budget.reservedBytes() == 0 && budget.searchWork() <= cap, "budget");
    }

    public static void main(String[] args) {
        for (int order : new int[]{-1, 443, 1011}) {
            probe(order, 2, 147000, 0);
            for (int slice : new int[]{1, 512, 1023, 1024}) {
                probe(order, 2, 221000, slice);
                probe(order, 3, 221000, slice);
            }
        }
        System.out.println("CountTurnReachabilityTest passed");
    }
}
