// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

/** A live restricted subtree must hand service back exactly once per visit.
 * No intervention in branch setup, learned constraints, or strategy selection. */
public final class HistoricalBatchQuantumTest {
    private static void check(boolean condition, String detail) {
        if (!condition) throw new AssertionError(detail);
    }

    private static List<ExactLinearProgram.Constraint> pigeon(int pigeons, int holes) {
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        for (int i = 0; i < pigeons; i++) {
            var terms = new LinkedHashMap<Integer, BigInteger>();
            for (int j = 0; j < holes; j++) terms.put(i * holes + j, BigInteger.ONE.negate());
            rows.add(new ExactLinearProgram.Constraint(terms, BigInteger.ONE.negate()));
        }
        for (int j = 0; j < holes; j++) {
            var terms = new LinkedHashMap<Integer, BigInteger>();
            for (int i = 0; i < pigeons; i++) terms.put(i * holes + j, BigInteger.ONE);
            rows.add(new ExactLinearProgram.Constraint(terms, BigInteger.ONE));
        }
        return rows;
    }

    private static void run(long quantum, int stopAfter, int warm, boolean feasible) {
        var budget = new PlanningBudget(0, 4_000_000, 128L << 20, () -> false, System::nanoTime);
        int holes = 6, pigeons = feasible ? holes : holes + 1;
        var stock = new LinkedHashMap<String, Long>();
        var recipes = new ArrayList<GraphRecipe<String>>();
        for (int i = 0; i < pigeons * holes; i++) {
            stock.put("token" + i, 1L);
            recipes.add(new GraphRecipe<>("r" + i, "r" + i,
                    List.of(new GraphRecipe.Slot<>("token" + i, 1)), Map.of("T", 1L)));
        }
        var compiler = new GraphCompiler<>(recipes);
        try (var model = RecipeCountModel.create(compiler, "T", 1, stock, Map.of(), Set.of(), Set.of(), false, budget);
             var execution = new CountExecution<>(model, budget);
             var branch = new IntegerCountBranch<>(model, execution, "T", 1, stock, Map.of(), Set.of(), false,
                     false, budget, System.nanoTime(), pigeon(pigeons, holes))) {
            budget.operations(PlanningBudget.Operation.SCAN, 0, warm);
            long start = budget.threadTicks(), delivered = 0;
            for (int turn = 0; turn < 8 && branch.state == IntegerCountBranch.State.OPEN; turn++) {
                var parent = new AnytimeQueue(budget);
                parent.add("ancestor", quantum * PlanningBudget.WORK_SCALE, 0);
                var polls = new AtomicInteger();
                long before = budget.threadTicks();
                boolean interrupt = turn == 0;
                long[] stopped = {-1};
                try (var outer = parent.select().begin()) {
                    branch.run(List.of(), List.of(), List.of(), null, () -> {
                        long now = budget.threadTicks();
                        if (stopped[0] >= 0 && now != stopped[0]) throw new AssertionError("work after stop");
                        boolean stop = interrupt && polls.incrementAndGet() >= stopAfter;
                        if (stop || budget.yieldRequested()) {
                            stopped[0] = now;
                            return true;
                        }
                        return false;
                    });
                }
                long spent = budget.threadTicks() - before;
                check(stopped[0] < 0 || stopped[0] == before + spent, "new atomic work after stop");
                check(turn != 0 || stopAfter != 1 || spent == 0, "stopped subtree still charged work");
                check(turn == 0 && stopAfter == 1 || spent > 0, "live subtree made no progress");
                long charged = branch.drainWorkTicks();
                delivered += charged;
                check(charged == spent && branch.drainWorkTicks() == 0, "service lost or paid twice");
                check(branch.limit == null && branch.state != IntegerCountBranch.State.UNRESOLVED, "turn became failure");
                check((feasible && branch.state != IntegerCountBranch.State.DEAD) ||
                        (!feasible && branch.state != IntegerCountBranch.State.FOUND), "invalid branch conclusion");
            }
            check(budget.threadTicks() - start == delivered && delivered > 0, "pause and resume accounting");
        }
        check(budget.reservedBytes() == 0, "branch leaked workspace");
    }

    public static void main(String[] args) {
        for (boolean feasible : List.of(false, true)) for (int warm = 0; warm < 4; warm++) {
            for (long q : new long[]{1, 2, 4, 16, 64, 256, 1024, 4096}) run(q, Integer.MAX_VALUE, warm, feasible);
            for (int stop : new int[]{1, 2, 3, 5, 11, 23}) run(100_000, stop, warm, feasible);
        }
        System.out.println("Historical quantum: 112 live cut and resume probes passed");
    }
}
