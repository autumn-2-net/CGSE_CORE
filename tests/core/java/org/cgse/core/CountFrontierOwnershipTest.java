// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** Directed scheduling boundary probes. Only the transfer mode mounts an interrupted parent. */
public final class CountFrontierOwnershipTest {
    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    private static Object read(Object owner, String key) throws ReflectiveOperationException {
        var field = owner.getClass().getDeclaredField(key);
        field.setAccessible(true);
        return field.get(owner);
    }

    private static void set(Object owner, String key, Object value) throws ReflectiveOperationException {
        var field = owner.getClass().getDeclaredField(key);
        field.setAccessible(true);
        field.set(owner, value);
    }

    private static GraphRecipe<String> one(String id, String in, String out) {
        return new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>(in, 1)), Map.of(out, 1L));
    }

    private static void transfer(boolean next) throws Exception {
        var b = new PlanningBudget(0, 40_000_000, 40_000_000, 8192, 256L << 20, () -> false, System::nanoTime, next);
        var recipes = List.of(one("a", "A", "T"), one("b", "B", "T"));
        var full = new GraphCompiler<>(recipes);
        var stock = Map.of("A", 1L, "B", 1L);
        var w = new GraphPlanningWork<>(full, "T", 2, stock, false, true, b).catalysts(CatalystPolicy.MINIMAL);
        long started = (long) read(w, "started");
        try (var views = new GraphStockViewPortfolio<>(full, "T", 2, stock, Set.of(), Map.of(), Set.of(),
                false, true, CatalystPolicy.MINIMAL, b, started);
             var counts = new IntegerCountSearch<>(new GraphCompiler<>(recipes), "T", 2, stock, Map.of(),
                     Set.of(), Set.of(), false, true, b, started)) {
            var q = new QuantityAnalysis<>(full, "T", 2, stock, Set.of(), Map.of(), Set.of(), b, true);
            set(w, "quantities", q);
            while (!q.readyForHeavyAnalysis()) check(!q.step(), "fixture ended before heavy quantity handoff");
            check(!q.hasBinaryChoices() && q.scoutCountsBeforeHeavyAnalysis(), "fixture did not admit late scout");
            counts.scout(1);
            while (!counts.step()) {}
            long paid = (long) read(counts, "work");
            check(counts.paused() && paid > 0, "fixture did not retain paid frontier");
            set(read(views, "neighborhood"), "search", counts);
            set(views, "paused", true);
            set(w, "stockView", views);
            set(w, "stockViewTried", true);
            set(w, "stockPausedAt", b.searchWork());
            set(w, "initialSourcesChecked", true);
            set(w, "quantityDeferred", true);
            set(w, "quickSearchStarted", b.searchWork());
            set(w, "quickSearchAllowance", q.quickSearchAllowance());
            b.charge(q.quickSearchAllowance());
            System.out.println("transfer retained_work=" + paid + " next=" + next);
            w.step();
            check(read(w, "countSearch") == counts, "missed transfer or substituted a fresh count search");
            check(read(read(views, "neighborhood"), "search") == null, "old owner retained a second reference");
            long ceiling = (long) read(counts, "allowance");
            check(ceiling > paid && ceiling - paid <= 524288, "transferred scout exceeded first grant " + ceiling);
            while (!w.step()) {}
            var plan = w.result();
            check(plan.feasible() && plan.initial().equals(stock) && plan.patternTimesExact().size() == 2,
                    "expected one A and one B to fund T twice");
            PlanVerifier.verify(plan);
            PlanVerifier.verifyRuntimeInventory(plan);
        } finally {
            w.close();
            check(b.reservedBytes() == 0, "handoff leak " + b.reservedBytes());
        }
    }

    private static CountConflict floor(int recipes, int boost) {
        Map<Integer, BigInteger> row = new LinkedHashMap<>();
        for (int i = 0; i < recipes; i++) row.put(i, BigInteger.valueOf(i == 0 ? 1 + boost : 1));
        // A0 to G crosses nine required layers. Any nonnegative boost still
        // makes a weighted total of at most eight impossible.
        return new CountConflict(List.of(new ExactLinearProgram.Constraint(row, BigInteger.valueOf(8))));
    }

    private static void exchange(boolean next) throws Exception {
        var b = new PlanningBudget(0, 40_000_000, 40_000_000, 8192, 256L << 20, () -> false, System::nanoTime, next);
        var recipes = new ArrayList<GraphRecipe<String>>();
        for (int layer = 0; layer < 9; layer++) for (int fuel = 1; fuel <= 2; fuel++) {
            String id = "r" + layer + "/" + fuel;
            recipes.add(new GraphRecipe<>(id, id,
                    List.of(new GraphRecipe.Slot<>("F", fuel), new GraphRecipe.Slot<>("A" + layer, 1)),
                    Map.of(layer == 8 ? "G" : "A" + (layer + 1), 1L)));
        }
        var stock = Map.of("F", 9L, "A0", 1L);
        Collections.shuffle(recipes, new Random(0));
        var full = new GraphCompiler<>(List.copyOf(recipes));
        Collections.reverse(recipes);
        var other = new GraphCompiler<>(List.copyOf(recipes));
        try (var proofs = new OrderProofs<>(RecipeCountModel.forProofs(other, "G", 1, stock, Map.of(),
                Set.of(), Set.of(), true, b), b)) {
            check(proofs.model != null && proofs.model.recipes.size() == 18, "missing comparison model");
            var published = new ArrayList<CountConflict>();
            for (int i = 0; i < 16; i++) published.add(floor(18, i));
            proofs.publish(proofs.model, published);
            try (var counts = new IntegerCountSearch<>(full, "G", 1, stock, Map.of(),
                    Set.of(), Set.of(), false, true, b, 1234L, proofs)) {
                check(counts.admitted(), "missing primary model");
                CountConflictPool pool = (CountConflictPool) read(counts, "choiceConflicts");
                check(pool.snapshot().size() == 16, "first read did not import the comparison facts");
                counts.scout(1);
                while (!counts.step()) {}
                check(counts.paused(), "fixture ended before transfer");
                long previous = pool.revision();
                long first = b.searchWork();
                counts.resumeBounded(1);
                long imported = b.searchWork() - first;
                check(pool.revision() == previous, "fixture changed the destination pool before observation");
                while (!counts.step()) {}
                check(counts.paused(), "fixture ended before second transfer");
                previous = pool.revision();
                first = b.searchWork();
                counts.resumeBounded(1);
                long repeated = b.searchWork() - first;
                System.out.println("exchange next=" + next + " first=" + imported + " repeated=" + repeated
                        + " grant=1 revision=" + previous);
                check(pool.revision() == previous, "fixture imported changed facts on second observation");
                while (!counts.step()) {}
                check(counts.paused(), "fixture ended before new fact");
                previous = pool.revision();
                proofs.publish(proofs.model, List.of(floor(18, 16)));
                counts.resumeBounded(1);
                check(pool.revision() > previous, "changed revision never reached the retained consumer");
                check(repeated == 0 && imported == 0, "same ordered proof payload was translated again without a change");
            }
        }
        check(b.reservedBytes() == 0, "exchange leak " + b.reservedBytes());
    }

    private static void validation(boolean next) {
        var b = new PlanningBudget(0, 1_000_000, 1_000_000, 8192, 64L << 20, () -> false, System::nanoTime, next);
        var c = new GraphCompiler<>(List.of(one("a", "ore", "T"), one("b", "ore", "T")));
        try (var views = new GraphStockViewPortfolio<>(c, "T", 1, Map.of("ore", 1L), Set.of(), Map.of(), Set.of(),
                false, true, CatalystPolicy.STOCK, b, 1234L)) {
            while (!views.step()) {}
            int a = views.proposalView();
            check(a == 0, "expected original first");
            b.charge(300_000);
            views.feedback(CandidateFeedback.INCONCLUSIVE);
            views.validationWork(a, 300_000);
            check(views.step() && views.paused(), "initial validation bypassed grant");
            long prior = views.searchWork();
            views.resume(100_000);
            while (!views.step()) {}
            int q = views.proposalView();
            check(q >= 6, "expected quantitative first on resumed portfolio");
            // Simulated cost of the outermost proposal validator, charged exactly once.
            b.charge(350_000);
            views.feedback(CandidateFeedback.INCONCLUSIVE);
            long charged = b.searchWork();
            views.validationWork(q, 350_000);
            check(b.searchWork() == charged, "validation charged twice");
            boolean yielded = views.step();
            System.out.println("validation next=" + next + " view=" + q + " resumed=100000 used=" +
                    (views.searchWork() - prior) + " yielded=" + yielded + " paused=" + views.paused());
            check(yielded && views.paused(), "quantitative validation did not yield after exceeding the parent turn");
            views.resume(80_000);
            while (!views.step()) {}
            check(views.result() != null, "turn expiry lost sibling candidates");
        } finally {
            check(b.reservedBytes() == 0, "view leak " + b.reservedBytes());
        }
    }

    public static void main(String[] args) throws Exception {
        for (boolean next : new boolean[]{false, true}) {
            transfer(next);
            exchange(next);
            validation(next);
        }
    }
}
