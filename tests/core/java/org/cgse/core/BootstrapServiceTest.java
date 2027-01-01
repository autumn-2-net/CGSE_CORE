// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

/** Interrupting feed recovery with a stock view must not retire its firing word. */
public final class BootstrapServiceTest {
    private static final long LIMIT = 620_000;
    private static final Map<String, Long> STOCK = Map.of(
            "R", 8L, "X", 1L, "Y", 44L, "s0", 2L, "feed_0", 1L << 30);

    private static GraphRecipe<String> one(String name, String in, long debit, String out, long credit) {
        return new GraphRecipe<>(name, name, List.of(new GraphRecipe.Slot<>(in, debit, 0)), Map.of(out, credit));
    }

    private static List<GraphRecipe<String>> recipes(int stages) {
        // Independent witness. Run the feed twice, then rod, finish,
        // ingot x5, cast x5, gas x5, fluid, rod x5, finish, ingot x5,
        // cast x5, rod x4. After delivering 48 T, 23 T remain and the
        // original R, X, Y and s0 are fully restored.
        var rows = new ArrayList<GraphRecipe<String>>();
        rows.add(new GraphRecipe<>("finish", "finish", List.of(
                new GraphRecipe.Slot<>("R", 10, 0), new GraphRecipe.Slot<>("Y", 44, 1),
                new GraphRecipe.Slot<>("leaf", 1, 2)), Map.of("T", 48L)));
        rows.add(one("rod", "X", 1, "R", 2));
        rows.add(one("fluid", "G", 220, "Y", 220));
        rows.add(one("cast", "I", 85, "X", 1));
        rows.add(one("ingot", "T", 1, "I", 85));
        rows.add(one("gas", "T", 3, "G", 44));
        rows.add(one("line0", "s0", 1, "s1", 1));
        var outputs = new LinkedHashMap<String, Long>();
        outputs.put("X", 2L);
        outputs.put("Y", 88L);
        rows.add(new GraphRecipe<>("grow", "grow", List.of(
                new GraphRecipe.Slot<>("s1", 1, 0), new GraphRecipe.Slot<>("X", 1, 1),
                new GraphRecipe.Slot<>("Y", 44, 2)), outputs));
        for (int i = 0; i < stages; i++)
            rows.add(one("feed" + i, "feed_" + i, 1, i == stages - 1 ? "leaf" : "feed_" + (i + 1), 1));
        return rows;
    }

    private static void solve(int stages, boolean handoff, boolean cancel) throws Exception {
        var flag = new AtomicBoolean();
        var memory = new PlanningMemory(128L << 20);
        var budget = new PlanningBudget(0, LIMIT, LIMIT, 8192, 128L << 20,
                flag::get, System::nanoTime).memory(memory);
        var rows = recipes(stages);
        var compiler = new GraphCompiler<>(rows);
        ExecutorService worker = handoff ? Executors.newSingleThreadExecutor() : null;
        var work = new GraphPlanningWork<>(compiler, "T", 48, STOCK, true, true, budget)
                .catalysts(new CatalystPolicy(4096, 64));
        try {
            boolean done = false;
            int slices = 0;
            Callable<Boolean> turn = () -> {
                for (int i = 0; i < 97; i++) if (work.step()) return true;
                return false;
            };
            while (!done) {
                if (cancel && budget.searchWork() >= LIMIT / 2) {
                    flag.set(true);
                    try {
                        work.step();
                        throw new AssertionError("Cancelled request advanced");
                    } catch (CancellationException expected) {
                        return;
                    }
                }
                done = handoff && ++slices % 2 == 0 ? worker.submit(turn).get() : turn.call();
            }
            var result = work.result();
            if (!result.status().executable() || !result.missingExact().isEmpty() || work.originalProofComplete())
                throw new AssertionError("Lost stock solution " + result.status() + " " + result.missingExact());
            var byId = new HashMap<String, GraphRecipe<String>>();
            for (var row : rows) byId.put(row.id(), row);
            for (var selected : result.recipes().values()) {
                var physical = byId.get(selected.id());
                if (physical == null || !physical.binding().equals(selected.binding()) ||
                        !physical.slots().equals(selected.slots()) ||
                        !physical.executionOutputs().equals(selected.executionOutputs()))
                    throw new AssertionError("Altered physical source");
            }
            PlanVerifier.verify(result);
            PlanVerifier.verifyRuntimeInventory(result);
            for (var e : result.initialExact().entrySet())
                if (e.getValue().compareTo(BigInteger.valueOf(STOCK.getOrDefault(e.getKey(), 0L))) > 0)
                    throw new AssertionError("Unfunded input " + e.getKey());
            if (budget.searchWork() > LIMIT || budget.compilationWork() > LIMIT)
                throw new AssertionError("Request limit exceeded");
        } finally {
            work.close();
            if (worker != null) worker.shutdownNow();
            if (budget.reservedBytes() != 0 || memory.used() != 0) throw new AssertionError("Leaked recovery state");
        }
    }

    public static void main(String[] args) throws Exception {
        solve(320, false, false);
        solve(480, true, false);
        solve(320, false, true);
    }
}
