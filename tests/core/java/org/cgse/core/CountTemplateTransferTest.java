// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import static java.math.BigInteger.*;

/** Only a checked consequence of unchanged material axioms is transferable. */
public final class CountTemplateTransferTest {
    private static final List<GraphRecipe<String>> RECIPES = List.of(recipe("a", 2), recipe("b", 4));

    private static GraphRecipe<String> recipe(String id, long ore) {
        return new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>("ore", ore)), Map.of("out", 2L));
    }

    private static PlanningBudget account(long work, long writes, long bytes) {
        return new PlanningBudget(0, work, work, writes, bytes, () -> false, System::nanoTime);
    }

    private static PlanningBudget owner() { return account(100_000, 4096, 8L << 20); }

    private static RecipeCountModel<String> create(List<GraphRecipe<String>> rows, long stock, long demand, PlanningBudget b) {
        return RecipeCountModel.forShell(rows, Map.of("out", valueOf(demand)), Map.of("ore", stock), Set.of(), b);
    }

    private static void check(boolean condition) {
        if (!condition) throw new AssertionError();
    }

    private static ExactLinearProgram.Constraint consequence(RecipeCountModel<String> model, long bound) {
        int b = model.recipes.get(0).id().equals("b") ? 0 : 1;
        return new ExactLinearProgram.Constraint(Map.of(b, ONE), valueOf(bound));
    }

    private static long publish(CountRowTemplates cache, long stock, boolean forged, boolean disabled) {
        var b = account(100_000, disabled ? 0 : 4096, 8L << 20);
        try (var model = create(RECIPES, stock, 3, b);
             var views = CountModelViews.create(model.constraints, new BigInteger[]{ZERO, ZERO},
                     new BigInteger[]{TEN, TEN}, b)) {
            model.rowTemplates = cache;
            views.retainTemplates(model);
            var cut = new CountLpLearning.Cut(consequence(model, forged ? -1 : (stock - 3) / 2),
                    Map.of(model.rowKeys.indexOf("ore"), ONE, model.rowKeys.indexOf("out"), ONE), TWO);
            long before = b.threadTicks(), writes = b.cachePreparationWork();
            views.publishCuts(views.original(), List.of(cut), 0, new Object());
            check(views.cutVersion() == (forged ? 0 : 1));
            check((forged || disabled) == (b.cachePreparationWork() == writes));
            return b.threadTicks() - before;
        } finally { check(b.reservedBytes() == 0); }
    }

    private enum Expected { TRANSFER, DERIVE, MISS }

    private static void query(CountRowTemplates cache, List<GraphRecipe<String>> rows, long stock, long demand,
                              Expected expected) {
        var source = owner();
        var b = expected == Expected.DERIVE ? owner() : account(1, 0, 32L << 10);
        if (expected != Expected.DERIVE) b.check();
        var journal = new CountProof.Journal(1L << 20);
        b.proofJournal(journal);
        try (var model = create(rows, stock, demand, source)) {
            long start = b.threadTicks(), service = b.serviceTicks();
            var result = cache.reuse(model, b);
            check((expected == Expected.DERIVE) == (b.threadTicks() > start));
            check(b.cacheAccessWork() > 0 && b.serviceTicks() > service && !b.workRejected() && b.cachePreparationWork() == 0);
            check(result.size() == (expected == Expected.MISS ? 0 : 1) && journal.derivations().size() == result.size());
            if (result.isEmpty()) return;
            var row = result.get(0).row();
            check(row.equals(consequence(model, Math.floorDiv(stock - demand, 2))));
            var proof = journal.derivations().get(0);
            check(CountProof.verify(proof, 10_000) == CountProof.Verdict.VERIFIED &&
                    proof.variables() == model.recipes.size() && proof.axioms().size() == 2 &&
                    proof.steps().get(proof.steps().size() - 1).consequence().equals(CountProof.row(row)));
            for (var axiom : proof.axioms()) check(model.constraints.stream().map(CountProof::row).anyMatch(axiom::equals));
        } finally { check(source.reservedBytes() == 0 && b.reservedBytes() == 0); }
    }

    public static void main(String[] args) {
        var cache = new CountRowTemplates();
        publish(cache, 5, true, false);
        check(cache.cacheMetrics().entries() == 0);
        long control = publish(cache, 5, false, true);
        check(control > 0 && cache.cacheMetrics().entries() == 0);
        check(publish(cache, 5, false, false) == control && cache.cacheMetrics().entries() == 1);
        query(cache, RECIPES, 5, 3, Expected.TRANSFER);
        query(cache, RECIPES, 9, 3, Expected.DERIVE);
        query(cache, RECIPES, 5, 6, Expected.DERIVE);
        query(cache, List.of(RECIPES.get(1), RECIPES.get(0)), 5, 3, Expected.DERIVE);
        query(cache, List.of(RECIPES.get(0), recipe("b", 3)), 5, 3, Expected.MISS);
        query(cache, List.of(RECIPES.get(0), recipe("other", 4)), 5, 3, Expected.MISS);
        query(cache, RECIPES, 5, 3, Expected.TRANSFER);
        publish(cache, 9, false, false);
        check(cache.cacheMetrics().entries() == 1);
        query(cache, RECIPES, 9, 3, Expected.TRANSFER);
        query(cache, RECIPES, 5, 3, Expected.DERIVE);
    }
}
