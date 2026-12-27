// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.FutureTask;

/** A scheduled word can outlive the probe's admission quota, never the request. */
public final class SupplySettlementTest {
    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    // Every delivered unit must traverse the entire chain. The opening
    // token is returned exactly once at its end. One or two terminal
    // debits are one unit short, and "power" is exactly funded.
    private static List<GraphRecipe<String>> graph(int length, boolean two) {
        List<GraphRecipe<String>> graph = new ArrayList<>();
        var inputs = new ArrayList<GraphRecipe.Slot<String>>();
        inputs.add(new GraphRecipe.Slot<>("r", 1));
        if (two) inputs.add(new GraphRecipe.Slot<>("s", 2));
        inputs.add(new GraphRecipe.Slot<>("power", 1));
        inputs.add(new GraphRecipe.Slot<>("0", 1));
        graph.add(new GraphRecipe<>("first", "first", inputs, Map.of("1", 1L)));
        for (int i = 1; i < length; i++) graph.add(new GraphRecipe<>("t" + i, "t" + i,
                List.of(new GraphRecipe.Slot<>("" + i, 1)), Map.of("" + (i + 1), 1L)));
        graph.add(new GraphRecipe<>("last", "last", List.of(new GraphRecipe.Slot<>("" + length, 1)),
                Map.of("G", 1L, "0", 1L)));
        return graph;
    }

    private enum Stop { NONE, CANCEL, CHARGE }

    private static long run(int length, int cap, boolean two, boolean migrate, Stop stop) throws Exception {
        var stock = Map.of("r", 8L, "s", 17L, "power", 9L, "0", 1L);
        var memory = new PlanningMemory(16L << 20);
        var budget = new PlanningBudget(0, cap, cap, 8192, 16L << 20, () -> false, System::nanoTime, true).memory(memory);
        var compiler = new GraphCompiler<>(graph(length, two));
        try (var arm = new CountSupplySearch<>(compiler, "G", 9, stock, Set.of(), true, budget, 0)) {
            for (int turn = 1; ; turn++) {
                boolean complete;
                if (migrate && turn % 37 == 0) {
                    var step = new FutureTask<>(arm::step);
                    var worker = new Thread(step);
                    worker.start();
                    worker.join();
                    complete = step.get();
                } else complete = arm.step();
                if (complete || stop != Stop.NONE && arm.result() != null) break;
            }
            var witness = arm.result();
            var expected = two ? Map.of("r", BigInteger.ONE, "s", BigInteger.ONE) : Map.of("r", BigInteger.ONE);
            check(witness != null && arm.blocked() && expected.equals(witness.missingExact()), "lost bill or proof");
            PlanVerifier.verify(witness.fundedForVerification());
            PlanVerifier.verifyRuntimeInventory(witness.fundedForVerification());
            check(budget.searchWork() <= cap && budget.compilationWork() <= cap, "request quota");
            if (stop == Stop.NONE) check(arm.tight(), "failed to compare proved terminal cuts");
            else {
                try {
                    if (stop == Stop.CANCEL) budget.cancel();
                    else budget.charge(budget.remainingWork() - 1);
                    while (!arm.step()) {}
                    throw new AssertionError("ignored request stop");
                } catch (PlanningBudget.Exhausted limit) {
                    check(stop == Stop.CHARGE && limit.limit() == PlanningBudget.Limit.SEARCH_LIMIT, "wrong limit");
                } catch (CancellationException cancelled) {
                    check(stop == Stop.CANCEL, "unexpected cancellation");
                }
                check(arm.blocked() && witness == arm.result(), "cleanup replaced the settled word");
            }
            return budget.nodes();
        } finally {
            check(budget.reservedBytes() == 0 && memory.used() == 0, "leaked supply lease");
            budget.closeMemory();
        }
    }

    public static void main(String[] args) throws Exception {
        for (boolean two : List.of(false, true)) {
            // The first limit falls in assembly, the second in physical replay.
            for (int cap : List.of(140616, 148428))
                check(run(217, cap, two, false, Stop.NONE) == run(217, cap, two, true, Stop.NONE),
                        "worker history changed the probe charge");
            run(32, 27648, two, false, Stop.NONE);
        }
        run(217, 140616, true, false, Stop.CANCEL);
        run(217, 148428, false, false, Stop.CHARGE);
    }
}
