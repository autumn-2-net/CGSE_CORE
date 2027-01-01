// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.util.*;
import java.util.concurrent.CancellationException;

/** The first physical use is cheap even when checking for a hidden repair
 * requires following many nominal returns without a monotonicity contract. */
public final class CapturedStateReturnClosureTest {
    private static final int FRESH = 40_000;
    private record Tool(boolean repair) implements StateFamily<Integer> {
        public String id() { return "unclassified"; }
        public boolean accepts(Integer key) { return key > 0 && key <= FRESH; }
        public long capacity(Integer key) { return key; }
        public Integer nominalAfterOne(Integer key) {
            if (key > 1) return key - 1;
            return repair ? 7 : null;
        }
        CapturedRecipe.Candidate<Integer> use(int state) {
            return new CapturedRecipe.Candidate<>(new CapturedRecipe.Amount<>(state, 1),
                    nominalAfterOne(state), false, false, this);
        }
    }

    private static void order(long bytes) {
        var tool = new Tool(false);
        var input = new CapturedRecipe.Input<>(1, List.of(tool.use(FRESH)), CapturedRecipe.InputMode.INDIVISIBLE);
        var recipe = new CapturedRecipe<>(List.of(input), List.of(new CapturedRecipe.Amount<>(0, 1)), false, false);
        var catalog = new CapturedCatalog<>(List.of(new CapturedCatalog.Entry<>("use", "use", recipe)), true);
        var stock = Map.of(FRESH, 1L);
        var budget = new PlanningBudget(0, 2_000_000, 2_000_000, 8192, bytes, () -> false, System::nanoTime);
        try (var work = catalog.begin(0, 1, stock, true, true, budget).conditionalPreviews(true)) {
            while (!work.step()) {}
            var plan = work.result().plan();
            if (plan.status().executable()) {
                PlanVerifier.verify(plan);
                PlanVerifier.verifyRuntimeInventory(plan);
                if (!plan.initial().equals(stock) || plan.recipes().size() != 1 ||
                        !plan.recipes().values().iterator().next().executionOutputs().equals(Map.of(0, 1L, FRESH - 1, 1L)))
                    throw new AssertionError("Unexpected tool debit or nominal return");
            } else if (bytes > 1L << 20 || plan.status().unresolved() == false &&
                    plan.status().stop() != PlanningStatus.Stop.MEMORY_LIMIT) {
                throw new AssertionError("Lost a valid use or proved a false shortage " + plan.status());
            }
        }
        if (budget.peakBytes() > bytes || budget.reservedBytes() != 0) throw new AssertionError("Closure storage");
    }

    private static void feedback(boolean reverse, boolean cancel) {
        var tool = new Tool(true);
        // Two declared roots. The long traversal also reaches the shorter
        // root, so the DFS index cannot be the discovery sequence number.
        var roots = new ArrayList<>(List.of(tool.use(FRESH), tool.use(4)));
        if (reverse) Collections.reverse(roots);
        var budget = new PlanningBudget(0, 2_000_000, 32L << 20, () -> false, System::nanoTime);
        try (var closure = new CapturedStateReturnClosure<>(Map.of(tool, roots), budget)) {
            while (!closure.step()) {
                if (cancel && budget.compilationWork() >= 100) budget.cancel();
            }
            var cycle = new HashSet<Integer>();
            closure.cycles().forEachRemaining(cycle::add);
            if (cancel || !closure.complete() || !cycle.equals(Set.of(1, 2, 3, 4, 5, 6, 7))
                    || closure.monotone() || closure.recordedReturn(FRESH) ||
                    !closure.recordedReturn(FRESH - 1) || !closure.recordedReturn(1))
                throw new AssertionError("Incorrect return closure " + cycle.size());
        } catch (CancellationException interrupted) {
            if (!cancel) throw interrupted;
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("Leaked traversal");
    }

    public static void main(String[] args) {
        order(32L << 20);
        order(1L << 20);
        feedback(false, false);
        feedback(true, false);
        feedback(false, true);
    }
}
