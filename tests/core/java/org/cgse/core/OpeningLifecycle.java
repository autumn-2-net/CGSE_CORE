// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.*;

/** Interrupt real continuations at their public yield boundaries.
 * Neither the inventory oracle nor the failure injector knows internal search phases. */
final class OpeningLifecycle {
    private enum Stop { WORK, TIME, MEMORY, CANCEL }

    static void sweep(List<GraphRecipe<String>> recipes, GraphPlan<String> original, Map<String, Long> stock,
                      boolean trade, boolean expectTrade, boolean expectReduction) {
        int cuts = 0;
        boolean reduced = false, alternative = false;
        var compiler = new GraphCompiler<>(recipes);
        for (int turns = 0;; turns++) {
            for (var stop : Stop.values()) {
                var time = new AtomicLong();
                var cancel = new AtomicBoolean();
                var budget = new PlanningBudget(1, 1_000_000, 64L << 20, cancel::get, time::get);
                boolean done = false;
                try (var order = new RefillProducerOrder<>(compiler, original.missingExact().keySet(), Set.of(), Set.of(), budget)) {
                    while (!order.step()) {}
                    budget.failureDetail("original proof");
                    try (var work = new RefillSupplySearch<>(original, order, stock, Set.of(), true, false, budget)) {
                        if (trade) work.tradeoffs(compiler, Set.of());
                        for (int turn = 0; turn < turns; turn++)
                            if (work.step()) { done = true; break; }
                        var retained = work.result();
                        RefillWordPruningTest.literalVerify(retained, stock, Set.of());
                        if (!retained.alternatives().isEmpty()) alternative = true;
                        if (!retained.missingExact().equals(original.missingExact())) {
                            if (!retained.netProductionVerified()) throw new AssertionError("Missing physical approval");
                            reduced = true;
                        }
                        if (done) {
                            if (cuts < Stop.values().length || expectTrade && !alternative || expectReduction && !reduced)
                                throw new AssertionError("No interruption coverage cuts=" + cuts + " reduced=" + reduced + " trade=" + alternative);
                            return;
                        }
                        long held = 0;
                        switch (stop) {
                            case WORK -> budget.charge(budget.remainingWork());
                            case TIME -> time.set(2_000_000);
                            case MEMORY -> { held = budget.availableBytes(); budget.reserve(held); }
                            case CANCEL -> cancel.set(true);
                        }
                        try {
                            while (!work.step()) {}
                            if (cancel.get()) throw new AssertionError("Lost cancellation");
                        } catch (CancellationException cancelled) {
                            if (!cancel.get()) throw cancelled;
                        } finally {
                            budget.release(held);
                        }
                        var result = work.result();
                        if (stop != Stop.MEMORY && result != retained) throw new AssertionError("Cut changed approved portfolio");
                        for (var entry : result.missingExact().entrySet())
                            if (entry.getValue().compareTo(retained.missingExact().getOrDefault(entry.getKey(), java.math.BigInteger.ZERO)) > 0)
                                throw new AssertionError("Increased payment " + entry);
                        RefillWordPruningTest.literalVerify(result, stock, Set.of());
                        for (var candidate : result.alternatives()) RefillWordPruningTest.literalVerify(candidate, stock, Set.of());
                        if (!"original proof".equals(budget.failureDetail())) throw new AssertionError("Replaced proof diagnostic");
                        cuts++;
                    }
                } finally {
                    if (budget.reservedBytes() != 0) throw new AssertionError("Workspace leak " + stop + " at " + turns);
                }
            }
        }
    }

    static void retainPublished(List<GraphRecipe<String>> recipes, Map<String, Long> stock, Map<String, Long> minimum,
                                int maxPrice) {
        var b = MissingMaterialExpansionTest.budget(4_000_000);
        var work = new GraphPlanningWork<>(new GraphCompiler<>(recipes), "G", 1, stock, Set.of(), minimum,
                !minimum.isEmpty(), true, b);
        try {
            boolean done;
            GraphPlan<String> accepted;
            do {
                done = work.step();
                accepted = work.latest().plan();
            } while (!done && !priced(accepted, maxPrice));
            if (!priced(accepted, maxPrice) || !accepted.netProductionVerified())
                throw new AssertionError("No certified publication " + (accepted == null ? "null" : accepted.missingExact()));
            b.charge(b.remainingWork());
            GraphPlan<String> result;
            try {
                while (!done) done = work.step();
                result = work.result();
            } catch (PlanningBudget.Exhausted cut) {
                result = work.limited(cut);
            }
            if (!PlanRetention.sameWitness(accepted, result) || !result.netProductionVerified() ||
                    !result.missingExact().equals(accepted.missingExact()))
                throw new AssertionError("Lost certified publication " + accepted.missingExact() + " -> " + result.missingExact());
            RefillWordPruningTest.literalVerify(result, stock, Set.of());
        } finally { work.close(); }
        if (b.reservedBytes() != 0) throw new AssertionError("Parent publication workspace");
    }

    private static boolean priced(GraphPlan<String> plan, int maxPrice) {
        return plan != null && plan.missing().size() == 1 && plan.missing().getOrDefault("B", Long.MAX_VALUE) <= maxPrice;
    }
}
