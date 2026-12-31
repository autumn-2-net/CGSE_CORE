// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Forced memory stalls and unevaluated siblings must not consume future worker grants. */
public final class CountFrontierTest {
    private static final Map<String, Long> STOCK = Map.of("ore", 1L);

    public static void main(String[] args) {
        if (run(1) != run(2048)) throw new AssertionError("Charged repeated scans of dormant siblings");
    }

    private static long run(int width) {
        var b = new PlanningBudget(0, 1_000_000, 1_000_000, 0, 32L << 20, () -> false, () -> 0L);
        var rule = new GraphRecipe<>("make", "make", List.of(new GraphRecipe.Slot<>("ore", 1)), Map.of("T", 1L));
        try (var model = RecipeCountModel.forProofs(new GraphCompiler<>(List.of(rule)), "T", 1, STOCK,
                     Map.of(), Set.of(), Set.of(), true, b);
             var execution = CountExecution.deferred(model, b);
             var pool = new CountScheduleContinuations<>(model, b);
             var service = new CountTreeService(b);
             var queue = new CountTreeFrontier<String>()) {
            if (width > 1) verifyHandoff(model, execution, pool, b, width);
            var receipt = branch(model, execution, pool);
            receipt.compiledCandidate(new BigInteger[]{BigInteger.ONE}, new PlanStep.Batch("make", 1));
            receipt.deferredVisit = true;
            queue.add(receipt);
            for (int i = 0; i < width; i++) {
                var cold = branch(model, execution, pool);
                cold.ownsPartition = true;
                queue.add(cold);
            }
            long mark = b.turnTicks();
            long pressure = b.availableBytes();
            b.reserve(pressure);
            try {
                for (int i = 0; i < 96; i++) {
                    if (visit(queue, service, b) != receipt)
                        throw new AssertionError("Refused an already paid worker");
                }
            } finally { b.release(pressure); }
            int resumed = 0;
            for (int i = 0; i < 48; i++) if (visit(queue, service, b) == receipt) resumed++;
            if (resumed != 24) throw new AssertionError("Memory stall banked credit: " + resumed);
            if (queue.size() != width + 1 || service.work() != 0)
                throw new AssertionError("Lost a domain or dispatched a debit twice");
            long elapsed = b.turnTicks() - mark;
            queue.keepReplays();
            if (queue.single() != receipt) throw new AssertionError("Dropped the funded replay");
            return elapsed;
        } finally {
            if (b.reservedBytes() != 0) throw new AssertionError("Leaked a ready branch");
        }
    }

    private static void verifyHandoff(RecipeCountModel<String> model, CountExecution<String> execution,
                                      CountScheduleContinuations<String> pool, PlanningBudget b, int width) {
        try (var queue = new CountTreeFrontier<String>(); var service = new CountTreeService(b)) {
            var witness = branch(model, execution, pool);
            witness.compiledCandidate(new BigInteger[]{BigInteger.ONE}, new PlanStep.Batch("make", 1));
            for (int i = 0; i < width; i++) {
                var child = branch(model, execution, pool);
                child.ownsPartition = true;
                queue.add(child);
            }
            queue.add(witness);
            while (queue.size() > 1) {
                try (var selected = queue.take(null, b, service).get(0)) {
                    if (selected == witness) return;
                }
            }
            throw new AssertionError("Cold siblings starved an existing replay");
        }
    }

    private static IntegerCountBranch<String> branch(RecipeCountModel<String> model, CountExecution<String> execution,
                                                       CountScheduleContinuations<String> pool) {
        return new IntegerCountBranch<>(model, execution, "T", 1, STOCK, Map.of(), Set.of(),
                false, true, model.budget, 0, List.of(), pool);
    }

    private static IntegerCountBranch<String> visit(CountTreeFrontier<String> queue, CountTreeService service,
                                                     PlanningBudget budget) {
        var wave = queue.take(null, budget, service);
        if (wave.size() != 1) throw new AssertionError("Lost the last runnable branch");
        var branch = wave.get(0);
        try {
            // Equal, auxiliary-only visits isolate the service clock from solver heuristics.
            branch.run(List.of(), List.of(), List.of(), null, () -> { budget.dispatch(); return true; });
            service.collect(branch);
            return branch;
        } finally { queue.add(branch); }
    }
}
