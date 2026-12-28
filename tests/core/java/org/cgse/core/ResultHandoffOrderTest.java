// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;

/** Move the exit between a paid child and its parent. No proof or plan is injected. */
public final class ResultHandoffOrderTest {
    private enum Exit { COMPLETE, LIMIT, MEMORY, CLOCK, CANCEL }

    private static final class Fixture {
        boolean armed;
        final PlanningBudget budget;
        final GraphPlanningWork<String> work;

        Fixture(List<GraphRecipe<String>> recipes, String target, long amount, Map<String, Long> stock,
                boolean preserve, boolean force) {
            budget = new PlanningBudget(60_000, 2_000_000, 2_000_000, 8192, 64L << 20, () -> false, () -> {
                if (armed) {
                    armed = false;
                    throw new IllegalStateException("clock after verified result");
                }
                return 0;
            });
            work = new GraphPlanningWork<>(new GraphCompiler<>(recipes), target, amount, stock, preserve, force, budget);
        }

        @SuppressWarnings("unchecked")
        <T> T read(String name) throws Exception {
            var field = GraphPlanningWork.class.getDeclaredField(name);
            field.setAccessible(true);
            return (T) field.get(work);
        }

        GraphPlan<String> finish(Exit exit, boolean done) {
            if (exit == Exit.COMPLETE) {
                while (!done) done = work.step();
                return work.result();
            }
            if (done) throw new AssertionError("Missed handoff before " + exit);
            if (exit == Exit.CLOCK) {
                armed = true;
                if (!work.step() || armed) throw new AssertionError("Missed clock fault");
                return work.result();
            }
            if (exit == Exit.CANCEL) budget.cancel();
            if (exit == Exit.LIMIT) budget.charge(budget.remainingWork());
            var reason = exit == Exit.MEMORY ? PlanningBudget.Limit.MEMORY_LIMIT : PlanningBudget.Limit.SEARCH_LIMIT;
            long before = budget.nodes();
            try {
                var answer = work.limited(new PlanningBudget.Exhausted(reason));
                if (exit == Exit.CANCEL || budget.nodes() != before) throw new AssertionError("Invalid interruption");
                return answer;
            } catch (CancellationException cancelled) {
                if (exit != Exit.CANCEL) throw cancelled;
                return null;
            }
        }

        void close() {
            work.close();
            if (budget.reservedBytes() != 0) throw new AssertionError("Leaked " + budget.reservedBytes());
        }
    }

    private static GraphRecipe<String> recipe(String id, String raw, long count, String output) {
        return new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>(raw, count)), Map.of(output, 1L));
    }

    private static void verifyRaw(GraphPlan<String> plan, long amount, int extras) {
        if (plan.feasible() || !plan.seeds().isEmpty() || !plan.netProductionVerified() ||
                !plan.initialExact().equals(plan.missingExact()) || plan.missingExact().size() != extras + 1 ||
                !BigInteger.valueOf(amount).equals(plan.missingExact().get("raw")))
            throw new AssertionError("Unexpected price " + plan.result() + " " + plan.missingExact());
        for (int i = 0; i < extras; i++)
            if (!BigInteger.valueOf(i + 7).equals(plan.missingExact().get("side" + i)))
                throw new AssertionError("Missing side input " + i);
        PlanVerifier.verify(plan.fundedForVerification());
    }

    private static void price(boolean cheapestFirst, int extras, boolean owner, Exit exit) throws Exception {
        var inputs = new ArrayList<GraphRecipe.Slot<String>>();
        inputs.add(new GraphRecipe.Slot<>("A", 1));
        for (int i = 0; i < extras; i++) inputs.add(new GraphRecipe.Slot<>("side" + i, i + 7));
        // Co-product and final-stock semantics keep both price candidates
        // alive long enough to interrupt the handoff. Check the original
        // single-output order separately, including its direct optimum.
        long cost = cheapestFirst ? 1 : 100;
        var f = new Fixture(List.of(recipe("useX", "X", 1, "A"), recipe("X", "raw", cost, "X"),
                recipe("useY", "Y", 1, "A"), recipe("Y", "raw", 101 - cost, "Y"),
                new GraphRecipe<>("finish", "finish", inputs, Map.of("G", 1L, "slag", 1L))), "G", 1, Map.of(), false, false);
        var w = f.work.catalysts(CatalystPolicy.MINIMAL);
        try {
            GraphPlan<String> first = null, better = null;
            boolean done;
            while (!(done = w.step())) {
                if (first == null) first = f.read("positiveRefillVerified");
                if (first == null) continue;
                MissingMaterialExpansion<String> expansion = f.read("missingExpansion");
                GraphPlan<String> candidate = expansion != null ? expansion.result() : f.read("result");
                if (candidate == null || !candidate.netProductionVerified() ||
                        !BigInteger.ONE.equals(candidate.missingExact().get("raw"))) continue;
                better = candidate;
                if (!owner || f.read("refillPublication") != null) break;
            }
            verifyRaw(Objects.requireNonNull(first), cost, extras);
            verifyRaw(Objects.requireNonNull(better), 1, extras);
            verifyRaw(w.latest().plan(), 1, extras);
            // Both operands were produced and replayed on this request. Comparing
            // them for display must not spend the last search unit or start a
            // second search after the cut.
            var accounting = new PlanningBudget(0, 1, () -> false);
            if (RefillFrontier.strictReduction(better, first, accounting) != (cost > 1)
                    || RefillFrontier.strictReduction(first, better, accounting)
                    || accounting.searchWork() != 0 || accounting.remainingWork() != 1)
                throw new AssertionError("Publication charged or reversed a verified comparison");
            accounting.charge(1);
            if (RefillFrontier.strictReduction(better, first, accounting))
                throw new AssertionError("Compared a trial after the work limit");
            var result = f.finish(exit, done);
            if (result != null) verifyRaw(result, 1, extras);
        } finally {
            f.close();
        }
    }

    private static void seed(boolean early, boolean owner, boolean force, Exit exit) throws Exception {
        seed(early, owner, force, exit, owner);
    }

    private static void seed(boolean early, boolean owner, boolean force, Exit exit, boolean cycle) throws Exception {
        long price = cycle ? 2 : 1;
        var maker = new GraphRecipe<>("make", "make", List.of(new GraphRecipe.Slot<>("S", 8),
                new GraphRecipe.Slot<>("R", 1)), Map.of("T", 1L, "S", 8L));
        // Terminal invoices can retire atomically with the seed
        // result. Retain that case and exercise transfer to the
        // expansion owner with a producible input as well.
        var chain = new GraphRecipe<>("make", "make", List.of(new GraphRecipe.Slot<>("S", 8),
                new GraphRecipe.Slot<>("ingot", 1)), Map.of("T", 1L, "S", 8L));
        var cast = recipe("cast", "R", price, "ingot");
        var choices = !owner ? List.of(maker) : !cycle ? List.of(cast, chain) :
                List.of(cast, chain, recipe("return", "ingot", 1, "R"));
        var f = new Fixture(choices, "T", 1, Map.of("S", 8L), true, force);
        var w = f.work.catalysts(CatalystPolicy.MINIMAL);
        try {
            SeedPortfolio<String> search;
            while ((search = f.read("seedOptimization")) == null)
                if (w.step()) throw new AssertionError("No seed optimization");
            GraphPlan<String> first = w.latest().plan();
            while (!search.step()) {
                var bound = search.result().seedOptimality();
                if (early && bound != null && bound.cardinalityProven()) break;
            }
            var best = search.result();
            var proof = best.seedOptimality();
            if (proof == null || !proof.cardinalityProven() || !proof.fundedPreview() || proof.types() != 1 ||
                    proof.lowerTypeBound() != 1 || proof.quantitiesParetoProven() == early ||
                    !best.seeds().equals(Map.of("S", 8L)) || !best.missing().equals(Map.of("R", price)) ||
                    !first.conditionalPreview() || first.seedOptimality() != null ||
                    !first.initialExact().equals(best.initialExact()) || !first.missingExact().equals(best.missingExact()))
                throw new AssertionError("Missed seed checkpoint " + proof);
            PlanVerifier.verify(first.fundedForVerification());
            PlanVerifier.verify(best.fundedForVerification());
            if (cycle) {
                var paid = w.latest().plan();
                if (!PlanRetention.sameWitness(paid, best) || !proof.equals(paid.seedOptimality()))
                    throw new AssertionError("Missing checked replacement before expansion");
                if (PlanRetention.sameWitness(first, paid))
                    throw new AssertionError("Expected distinct programs at the same price");
            }
            var result = f.finish(exit, cycle && w.step());
            if (result == null) return;
            if (result.feasible() || !result.initialExact().equals(best.initialExact()) ||
                    !result.missingExact().equals(best.missingExact()) || !result.seeds().equals(best.seeds()) ||
                    !proof.equals(result.seedOptimality()) || !result.patternTimes().equals(
                    owner ? Map.of("cast", 1L, "make", 1L) : Map.of("make", 1L)))
                throw new AssertionError("Seed proof overwritten " + exit + " " + result.seedOptimality());
            if (cycle && !PlanRetention.sameWitness(result, best))
                throw new AssertionError("A certificate crossed physical words");
            PlanVerifier.verify(result.fundedForVerification());
        } finally {
            f.close();
        }
    }

    // One approved child checkpoint, before the optional diagnostics in that
    // same child are allowed to finish. No requested-target rebasing is due.
    private static void paid(boolean targetStock, Exit exit) throws Exception {
        var f = new Fixture(List.of(new GraphRecipe<>("make","make",
                List.of(new GraphRecipe.Slot<>("raw", 5)), Map.of("G", 1L, "waste", 1L))), "G", 1,
                targetStock ? Map.of("G", 1L) : Map.of(), false, true);
        var w = f.work.catalysts(CatalystPolicy.MINIMAL);
        try {
            MissingMaterialExpansion<String> expansion;
            while ((expansion = f.read("positiveRefill")) == null)
                if (w.step()) throw new AssertionError("No early expansion");
            boolean done = false;
            while (expansion.result() == null || !expansion.productionVerifiedResult(expansion.result())) {
                if (done) throw new AssertionError("No checked refill");
                done = expansion.step();
            }
            verifyRaw(expansion.result(), 5, 0);
            var result = f.finish(exit, false);
            if (result != null) verifyRaw(result, 5, 0);
        } finally {
            f.close();
        }
    }

    private static void policy(boolean alternate, boolean expensive, Exit exit) throws Exception {
        var recipes = new ArrayList<GraphRecipe<String>>();
        var inputs = List.of(new GraphRecipe.Slot<>("S", 8), new GraphRecipe.Slot<>("R", expensive ? 100 : 1));
        recipes.add(new GraphRecipe<>("make", "make", inputs, Map.of("T", 1L, "S", 8L)));
        if (alternate) recipes.add(new GraphRecipe<>("spare", "spare", List.of(
                new GraphRecipe.Slot<>("S", 8), new GraphRecipe.Slot<>("R", expensive ? 1 : 100)), Map.of("T", 1L, "S", 8L)));
        var compiler = new GraphCompiler<>(recipes);
        var armed = new java.util.concurrent.atomic.AtomicBoolean();
        var b = new PlanningBudget(60_000, 2_000_000, 2_000_000, 8192, 64L << 20, () -> false, () -> {
            if (armed.getAndSet(false)) throw new IllegalStateException("Clock after completed seed child");
            return 0;
        });
        var trials = new ArrayList<GraphPlanningWork<String>>();
        var owner = new CatalystPlanningWork<>(CatalystPolicy.STOCK, b, p -> {
            var trial = new GraphPlanningWork<>(compiler, "T", 1, Map.of("S", 8L), true, true, b).catalysts(p);
            trials.add(trial);
            return trial;
        });
        try {
            var field = GraphPlanningWork.class.getDeclaredField("seedOptimization");
            field.setAccessible(true);
            while (trials.size() < 2 || field.get(trials.get(1)) == null)
                if (owner.step()) throw new AssertionError("No second trial");
            var search = (SeedPortfolio<?>) field.get(trials.get(1));
            while (!search.step()) {}
            var best = search.result();
            var proof = best.seedOptimality();
            if (proof == null || !proof.cardinalityProven() || !proof.quantitiesParetoProven() ||
                    !proof.fundedPreview()) throw new AssertionError("No seed evidence");
            PlanVerifier.verify(best.fundedForVerification());
            boolean settled = false;
            if (exit == Exit.COMPLETE) {
                while (!(settled = owner.step())) {}
            } else if (exit == Exit.CLOCK) {
                armed.set(true);
                settled = owner.step();
                if (armed.get()) throw new AssertionError("missed trigger");
            } else if (exit == Exit.LIMIT) b.charge(b.remainingWork());
            else if (exit == Exit.CANCEL) b.cancel();
            var result = settled ? owner.result() : owner.limited(new PlanningBudget.Exhausted(
                    exit == Exit.MEMORY ? PlanningBudget.Limit.MEMORY_LIMIT : PlanningBudget.Limit.SEARCH_LIMIT));
            // A stronger search can already choose "spare" inside the
            // seed child. Transfer proof only with its own physical word.
            boolean cheaper = !best.missing().equals(Map.of("R", expensive && !alternate ? 100L : 1L));
            if (exit == Exit.CANCEL || result.feasible() ||
                    !result.missing().equals(Map.of("R", expensive && !alternate ? 100L : 1L)) ||
                    !cheaper && (!proof.equals(result.seedOptimality()) || !result.patternTimes().equals(best.patternTimes())) ||
                    cheaper && result.seedOptimality() != null)
                throw new AssertionError("Wrong policy winner " + exit + " " + result.seedOptimality() + " "+result.missing());
            PlanVerifier.verify(result.fundedForVerification());
        } catch (CancellationException cancelled) {
            if (exit != Exit.CANCEL) throw cancelled;
        } finally {
            owner.close();
            if (b.reservedBytes() != 0) throw new AssertionError("policy memory");
        }
    }

    private static void direct() {
        for (boolean targetStock : List.of(false, true)) {
            var one = new Fixture(List.of(recipe("make", "raw", 5, "G")), "G", 1,
                    targetStock ? Map.of("G", 1L) : Map.of(), false, true);
            try {
                verifyRaw(one.finish(Exit.COMPLETE, false), 5, 0);
            } finally { one.close(); }
        }
        for (int extras : new int[]{0, 1, 5}) for (long cost : new long[]{1, 100}) {
            var inputs = new ArrayList<GraphRecipe.Slot<String>>();
            inputs.add(new GraphRecipe.Slot<>("A", 1));
            for (int i = 0; i < extras; i++) inputs.add(new GraphRecipe.Slot<>("side" + i, i + 7));
            var f = new Fixture(List.of(recipe("useX", "X", 1, "A"), recipe("X", "raw", cost, "X"),
                    recipe("useY", "Y", 1, "A"), recipe("Y", "raw", 101 - cost, "Y"),
                    new GraphRecipe<>("finish", "finish", inputs, Map.of("G", 1L))), "G", 1, Map.of(), false, true);
            try {
                while (f.work.latest().plan() == null)
                    if (f.work.step()) throw new AssertionError("First bill was not published early");
                verifyRaw(f.work.latest().plan(), 1, extras);
                verifyRaw(f.finish(Exit.COMPLETE, false), 1, extras);
            } finally { f.close(); }
        }
    }

    public static void main(String[] args) throws Exception {
        direct();
        for (var exit : Exit.values()) {
            policy(false, false, exit);
            policy(true, false, exit);
            policy(true, true, exit);
            paid(false, exit);
            paid(true, exit);
            for (boolean owner : List.of(false, true)) {
                seed(false, owner, true, exit);
                for (int count : new int[]{0, 1, 5})
                    for (boolean cheap : List.of(false, true)) price(cheap, count, owner, exit);
            }
            seed(false, true, true, exit, false);
            seed(false, false, false, exit);
            if (exit != Exit.COMPLETE) seed(true, false, true, exit);
        }
    }
}
