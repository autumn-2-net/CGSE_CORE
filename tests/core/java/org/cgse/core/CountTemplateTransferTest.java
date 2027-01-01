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
        if (expected != Expected.DERIVE) b.charge(1);
        var journal = new CountProof.Journal(1L << 20);
        b.proofJournal(journal);
        try (var model = create(rows, stock, demand, source)) {
            long start = b.threadTicks(), service = b.serviceTicks();
            var result = CountReceiptChecks.replay(cache, model, b);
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

    private static long prepare(GraphCompiler<String> compiler, long stock, boolean hit) {
        var b = account(100_000, 0, 16L << 20);
        long before = compiler.rowTemplates.cacheMetrics().hits();
        try (var search = new IntegerCountSearch<>(compiler, "out", 3, Map.of("ore", stock),
                Map.of(), Set.of(), Set.of(), false, false, b, System.nanoTime())) {
            while (!search.prepare()) {}
            check(search.admitted() && compiler.rowTemplates.cacheMetrics().hits() == before + (hit ? 1 : 0));
            return b.threadTicks();
        } finally { check(b.reservedBytes() == 0); }
    }

    private static void admission() {
        var compiler = new GraphCompiler<>(RECIPES);
        var b = owner();
        try (var model = RecipeCountModel.create(compiler, "out", 3, Map.of("ore", 5L), Map.of(),
                Set.of(), Set.of(), false, b)) {
            prepare(compiler, 5, false);
            long control = prepare(compiler, 5, false), changed = prepare(compiler, 9, false);
            var raw = new ExactLinearProgram.Constraint(Map.of(model.recipes.get(0).id().equals("b") ? 0 : 1, TWO), TWO);
            var cut = new CountLpLearning.Cut(raw,
                    Map.of(model.rowKeys.indexOf("ore"), ONE, model.rowKeys.indexOf("out"), ONE), ONE);
            RowTemplateChecks.offer(compiler.rowTemplates, model, model.constraints, cut, b);
            check(prepare(compiler, 5, true) == control);
            check(prepare(compiler, 9, false) == changed);
            check(prepare(compiler, 5, true) == control);

            var replay = CountReceiptChecks.replay(compiler.rowTemplates, model, b).get(0);
            check(replay.row() == raw && replay.normalized().equals(consequence(model, 1)));
            long bytes;
            var ordinary = owner();
            try (var pool = new CountCutPool(ordinary)) {
                check(pool.offer(raw));
                bytes = ordinary.reservedBytes();
            }
            check(ordinary.reservedBytes() == 0);
            for (long available : new long[]{bytes - 1, bytes}) {
                var limited = account(1, 0, available);
                limited.charge(1);
                try (var pool = new CountCutPool(limited)) {
                    check(pool.offer(replay) == (available == bytes));
                    check(limited.reservedBytes() == (available == bytes ? bytes : 0));
                    check(limited.cacheAccessWork() > 0 && !limited.workRejected());
                }
                check(limited.reservedBytes() == 0);
            }
        } finally { check(b.reservedBytes() == 0); }
    }

    private static CountLpLearning.Cut half(RecipeCountModel<String> model, String material) {
        int id = model.rowKeys.indexOf(material);
        var row = model.constraints.get(id);
        Map<Integer, BigInteger> terms = new TreeMap<>();
        row.terms().forEach((key, value) -> terms.put(key, value.divide(TWO)));
        var consequence = new ExactLinearProgram.Constraint(terms, row.upper().shiftRight(1));
        return new CountLpLearning.Cut(consequence, Map.of(id, ONE), TWO);
    }

    private static void partial(boolean changedFirst) {
        var cache = new CountRowTemplates();
        var b = owner();
        try (var model = create(RECIPES, 5, 3, b);
             var views = CountModelViews.create(model.constraints, new BigInteger[]{ZERO, ZERO},
                     new BigInteger[]{TEN, TEN}, b)) {
            model.rowTemplates = cache;
            views.retainTemplates(model);
            var ore = half(model, "ore");
            var out = half(model, "out");
            views.publishCuts(views.original(), changedFirst ? List.of(out, ore) : List.of(ore, out), 0, new Object());
        }
        try (var model = create(RECIPES, 11, 3, b)) {
            var exact = half(model, "out").row();
            var changed = half(model, "ore").row();
            var control = owner();
            long controlStart = control.threadTicks();
            check(CountReceiptChecks.replay(cache, model, control).size() == 2 && control.reservedBytes() == 0);
            long paid = control.threadTicks() - controlStart;
            long cost = control.searchWork();
            check(cost > 1 && paid > 0);
            for (long grant : new long[]{0, 1, cost - 1, cost, cost + 1}) {
                var limited = account(Math.max(1, grant), 0, 8L << 20);
                if (grant == 0) limited.charge(1);
                long start = limited.threadTicks();
                var rows = CountReceiptChecks.replay(cache, model, limited).stream().map(CountRowTemplates.Consequence::row).toList();
                check(rows.contains(exact) && rows.contains(changed) == (grant >= cost));
                check(limited.threadTicks() - start == (grant >= cost ? paid : 0));
                check(!limited.workRejected() && limited.reservedBytes() == 0);
            }
        } finally { check(b.reservedBytes() == 0); }
    }

    public static void main(String[] args) {
        admission();
        partial(true);
        partial(false);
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
