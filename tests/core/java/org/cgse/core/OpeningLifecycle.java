// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.*;

/** Interrupt real continuations at their public yield boundaries.
 * Neither the inventory oracle nor the failure injector knows internal search phases. */
final class OpeningLifecycle {
    // Manual callers own the same limit boundary as graph planning.
    // At actual exhaustion require the paid word to be present already.
    // No memory, deadline, cancellation or local exception is swallowed.
    static boolean fundedTurn(CountPayments<String> payments, PlanningBudget budget) {
        try {
            return payments.step();
        } catch (PlanningBudget.Exhausted stop) {
            if (stop.limit() != PlanningStatus.Stop.SEARCH_LIMIT || !budget.workRejected()) throw stop;
            var result = Objects.requireNonNull(payments.result(), "no paid result at the global limit");
            if (!result.status().executable() && !PlanRetention.preview(result)) throw stop;
            for (var paid : options(result)) {
                if (!paid.status().executable() && !PlanRetention.preview(paid)) throw stop;
                PlanVerifier.verify(paid.status().executable() ? paid : paid.fundedForVerification());
            }
            return true;
        }
    }

    private enum Stop { WORK, TIME, MEMORY, CANCEL }

    static void rejectStale(List<GraphRecipe<String>> recipes, GraphPlan<String> invalid, Map<String, Long> stock) {
        var b = MissingMaterialExpansionTest.budget(100_000);
        try (var work = new CountPayments<>(new GraphCompiler<>(recipes), invalid, stock,
                Set.of(), Set.of(), true, false, b)) {
            while (!work.step()) {}
            if (work.result() != null) throw new AssertionError("Accepted stale bindings");
        }
        if (b.reservedBytes() != 0) throw new AssertionError("Stale binding leak");
    }

    static List<GraphPlan<String>> options(GraphPlan<String> p) {
        if (p == null) throw new AssertionError("No verified receipt");
        var all = new ArrayList<GraphPlan<String>>();
        all.add(p);
        all.addAll(p.alternatives());
        return all;
    }

    // Check the whole offer against the order, never against seed choices
    // made for a different member. These small fixtures have unit tools.
    static void checkArchive(List<GraphRecipe<String>> catalog, GraphPlan<String> order,
                             GraphPlan<String> answer, Map<String, Long> stock,
                             Set<String> excluded, Set<String> external, boolean force) {
        var all = options(answer);
        if (answer.alternativesLimited()) throw new AssertionError("Trimmed archive without pressure");
        var binding = MissingMaterialExpansionTest.index(catalog);
        for (var p : all) {
            if (p != answer && !p.alternatives().isEmpty()) throw new AssertionError("Nested archive");
            if (!p.target().equals(order.target()) || p.amount() != order.amount() ||
                    p.preserveSeeds() != order.preserveSeeds()) throw new AssertionError("Changed request");
            var fixed = new HashSet<String>();
            var expected = new LinkedHashMap<>(order.seeds());
            RefillWordPruningTest.literalVerify(p, stock, external);
            var net = java.math.BigInteger.ZERO;
            for (var e : p.patternTimesExact().entrySet()) {
                var r = p.recipes().get(e.getKey());
                if (excluded.contains(e.getKey()) || !r.equals(binding.get(e.getKey())))
                    throw new AssertionError("Invalid binding " + e.getKey());
                net = net.add(e.getValue().multiply(java.math.BigInteger.valueOf(
                        r.outputs().getOrDefault(p.target(), 0L) - r.inputs().getOrDefault(p.target(), 0L))));
                if (p.preserveSeeds()) for (var input : r.inputs().entrySet())
                    if (input.getValue().equals(r.executionOutputs().get(input.getKey()))) {
                        fixed.add(input.getKey());
                        expected.merge(input.getKey(), input.getValue(), Math::max);
                    }
            }
            if (force && net.compareTo(java.math.BigInteger.valueOf(order.amount())) < 0)
                throw new AssertionError("Spent forced target");
            // Retained startup capital can exceed the order's floor. It
            // must come from a real debit in the prefix, not a final top-up.
            if (p.preserveSeeds() && !p.seeds().equals(expected)) {
                var balance = new HashMap<String, Long>();
                var peak = new HashMap<String, Long>();
                for (String id : RefillWordPruningTest.literalWord(p.steps())) {
                    var r = binding.get(id);
                    r.inputs().forEach((key, n) -> peak.merge(key, -balance.merge(key, -n, Math::addExact), Math::max));
                    r.outputs().forEach((key, n) -> balance.merge(key, n, Math::addExact));
                }
                p.seeds().forEach((key, n) -> {
                    if (peak.getOrDefault(key, 0L) >= n && !fixed.contains(key)) expected.merge(key, n, Math::max);
                });
            }
            if (!p.seeds().equals(expected))
                throw new AssertionError("Wrong reserves " + expected + " -> " + p.seeds() + " for " + p.missingExact());
            if (!p.status().executable() && order.status().conditionalPreview() &&
                    (!p.status().conditionalPreview() || p.seedOptimality() != null)) throw new AssertionError("Enlarged proof scope");
            for (var other : all) if (p != other && covers(other, p))
                throw new AssertionError("Dominated or duplicate receipt " + p.initialExact() + " by " + other.initialExact());
        }
        if (!answer.status().executable() && all.stream().noneMatch(p -> covers(p, order)))
            throw new AssertionError("Lost prior opening " + order.initialExact() + " -> " +
                    all.stream().map(GraphPlan::initialExact).toList());
    }

    // In the linear fixtures B and each intermediate m_i can be
    // exchanged 1:1 towards the return. Test the price of the displayed
    // form and separately require the exact B-denominated offer.
    static void checkCarrier(GraphPlan<String> answer, long price, Map<String, Long> stock) {
        var carrier = answer.missing();
        if (carrier.size() != 1 || !carrier.containsValue(price) ||
                carrier.keySet().stream().noneMatch(k -> k.equals("B") || k.matches("m[0-9]+")))
            throw new AssertionError("Expected one carrier x" + price + ", got " + carrier);
        var b = options(answer).stream().filter(q -> q.missing().equals(Map.of("B", price)))
                .findFirst().orElseThrow(() -> new AssertionError("Lost B x" + price + " for " + carrier));
        RefillWordPruningTest.literalVerify(b, stock, Set.of());
    }

    static void sweep(List<GraphRecipe<String>> recipes, GraphPlan<String> original, Map<String, Long> stock,
                      boolean expectTrade, boolean expectReduction) {
        sweep(recipes, original, stock, expectTrade, expectReduction, false);
    }

    static void sources(List<GraphRecipe<String>> recipes, GraphPlan<String> original) {
        sweep(recipes, original, Map.of(), false, true, true);
    }

    private static void sweep(List<GraphRecipe<String>> recipes, GraphPlan<String> original, Map<String, Long> stock,
                              boolean expectTrade, boolean expectReduction, boolean sources) {
        int cuts = 0;
        boolean reduced = false, alternative = false;
        var compiler = new GraphCompiler<>(recipes);
        for (int turns = 0;; turns++) {
            for (var stop : Stop.values()) {
                var time = new AtomicLong();
                var cancel = new AtomicBoolean();
                var budget = new PlanningBudget(1, 1_000_000, 64L << 20, cancel::get, time::get);
                budget.checkpoint();
                boolean done = false;
                try {
                    budget.failureDetail("original proof");
                    try (var opening = sources ? null : new CountPayments<>(compiler, original, stock, Set.of(), Set.of(), true, false, budget);
                         var moves = sources ? new CountSourceMoves<>(compiler, original, stock, Set.of(), Set.of(), true, false, budget, null) : null) {
                        if (opening != null) opening.retainUnchanged(false);
                        java.util.function.BooleanSupplier step = sources ? moves::step : opening::step;
                        java.util.function.Supplier<GraphPlan<String>> latest = sources ? moves::result : opening::result;
                        for (int turn = 0; turn < turns; turn++)
                            if (step.getAsBoolean()) { done = true; break; }
                        var retained = latest.get();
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
                        boolean interrupted = false;
                        switch (stop) {
                            case WORK -> budget.charge(budget.remainingWork());
                            case TIME -> time.set(2_000_000);
                            case MEMORY -> { held = budget.availableBytes(); budget.reserve(held); }
                            case CANCEL -> cancel.set(true);
                        }
                        try {
                            while (!step.getAsBoolean()) {}
                            if (cancel.get()) throw new AssertionError("Lost cancellation");
                        } catch (PlanningBudget.Exhausted limit) {
                            if (cancel.get()) throw limit;
                            interrupted = true;
                        } catch (CancellationException cancelled) {
                            if (!cancel.get()) throw cancelled;
                        } finally {
                            budget.release(held);
                        }
                        var result = latest.get();
                        if (result != retained && !result.status().executable()) {
                            requireRetained(retained, result, stop, turns);
                            for (var other : retained.alternatives()) requireRetained(other, result, stop, turns);
                        }
                        for (var entry : result.missingExact().entrySet())
                            if (entry.getValue().compareTo(retained.missingExact().getOrDefault(entry.getKey(), java.math.BigInteger.ZERO)) > 0)
                                throw new AssertionError("Increased payment " + entry);
                        RefillWordPruningTest.literalVerify(result, stock, Set.of());
                        for (var candidate : result.alternatives()) RefillWordPruningTest.literalVerify(candidate, stock, Set.of());
                        if (!interrupted && !"original proof".equals(budget.failureDetail())) throw new AssertionError("Replaced proof diagnostic");
                        cuts++;
                    }
                } finally {
                    if (budget.reservedBytes() != 0) throw new AssertionError("Workspace leak " + stop + " at " + turns);
                }
            }
        }
    }

    static boolean covers(GraphPlan<String> next, GraphPlan<String> old) {
        return next.missingExact().entrySet().stream().allMatch(e ->
                e.getValue().compareTo(old.missingExact().getOrDefault(e.getKey(), java.math.BigInteger.ZERO)) <= 0)
                && next.initialExact().entrySet().stream().allMatch(e ->
                e.getValue().compareTo(old.initialExact().getOrDefault(e.getKey(), java.math.BigInteger.ZERO)) <= 0)
                && next.seeds().entrySet().stream().allMatch(e -> e.getValue() <= old.seeds().getOrDefault(e.getKey(), 0L));
    }

    private static void requireRetained(GraphPlan<String> prior, GraphPlan<String> current, Stop stop, int turn) {
        if (covers(current, prior) || current.alternatives().stream().anyMatch(next -> covers(next, prior))) return;
        if (stop == Stop.MEMORY && current.alternativesLimited()) return;
        throw new AssertionError(stop + "@" + turn + " lost " + prior.initialExact() + " -> " + current.initialExact());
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
