// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.nio.file.Files;
import java.util.*;
import java.util.concurrent.*;

/** Inventory/demand and supply-boundary changes, with an independent exact derivation replay. */
public final class CountRowTemplatesTest {
    public static void main(String[] args) throws Exception {
        permutedParents();
        var recipes = List.of(recipe("a", "ore", 2, "out", 2), recipe("b", "ore", 4, "out", 2));
        var compiler = new GraphCompiler<>(recipes);
        var cache = compiler.rowTemplates;
        var initialBudget = budget();
        Map<String, ExactLinearProgram.Constraint> original;
        try (var model = RecipeCountModel.create(compiler, "out", 3, Map.of("ore", 5L), Map.of(), Set.of(), Set.of(), false, initialBudget)) {
            check(model != null, "Missing count model");
            original = Map.of("out", model.constraints.get(model.rowKeys.indexOf("out")),
                    "ore", model.constraints.get(model.rowKeys.indexOf("ore")));
            var low = new BigInteger[model.recipes.size()];
            var high = new BigInteger[low.length];
            Arrays.fill(low, BigInteger.ZERO);
            Arrays.fill(high, BigInteger.TEN);
            try (var views = CountModelViews.create(model.constraints, low, high, initialBudget)) {
                views.retainTemplates(model);
                views.publishCuts(views.available().get(0), List.of(divide(model, "ore", 2), divide(model, "out", 2)), 0, new Object());
            }
            check(cache.cacheMetrics().entries() == 2, "Original material cuts were not retained through the portfolio");
            var wrong = new CountLpLearning.Cut(new ExactLinearProgram.Constraint(Map.of(0, BigInteger.ONE), BigInteger.valueOf(-100)),
                    Map.of(model.rowKeys.indexOf("ore"), BigInteger.ONE), BigInteger.TWO);
            RowTemplateChecks.offer(cache, model, model.constraints, wrong, initialBudget);
            var branch = new ArrayList<>(model.constraints);
            branch.add(new ExactLinearProgram.Constraint(Map.of(0, BigInteger.ONE), BigInteger.ZERO));
            RowTemplateChecks.offer(cache, model, branch, new CountLpLearning.Cut(branch.get(branch.size() - 1), Map.of(branch.size() - 1, BigInteger.ONE), BigInteger.ONE), initialBudget);
            check(cache.cacheMetrics().entries() == 2, "Invalid or branch-local derivation was cached");
            long occupied = initialBudget.availableBytes() - 1024;
            check(initialBudget.tryReserve(occupied), "Unable to arrange bounded cache admission");
            try { check(CountReceiptChecks.replay(cache, model, initialBudget).isEmpty(), "Template scratch ignored available memory"); }
            finally { initialBudget.release(occupied); }
            check(cache.cacheMetrics().entries() == 2, "Memory refusal destroyed reusable templates");
        }
        check(initialBudget.reservedBytes() == 0, "Template capture workspace leak");

        var journal = new CountProof.Journal(16L << 20);
        var random = new Random(172912);
        for (int sample = 0; sample < 120; sample++) {
            long ore = sample % 2 == 0 ? 11 : random.nextInt(50), demand = 1 + random.nextInt(15), storedOut = random.nextInt(9);
            var shuffled = new ArrayList<>(recipes);
            Collections.shuffle(shuffled, random);
            var budget = budget();
            budget.proofJournal(journal);
            try (var model = RecipeCountModel.forShell(shuffled, Map.of("out", BigInteger.valueOf(demand)),
                    Map.of("ore", ore, "out", storedOut), Set.of(), budget)) {
                var cuts = CountReceiptChecks.replay(cache, model, budget);
                check(cuts.size() == 2, "Reordered recipes or changed RHS lost a reusable derivation");
                check(cuts.stream().anyMatch(cut -> cut.row().equals(divide(model, "ore", 2).row())) &&
                        cuts.stream().anyMatch(cut -> cut.row().equals(divide(model, "out", 2).row())), "A stale RHS or ordinal was reused");
                // Independent enumeration checks both relaxed and strengthened requests.
                for (int a = 0; a <= 12; a++) for (int b = 0; b <= 12; b++) {
                    var values = new BigInteger[] {BigInteger.valueOf(a), BigInteger.valueOf(b)};
                    if (model.constraints.stream().allMatch(row -> holds(row, values)))
                        for (var cut : cuts) check(holds(cut.row(), values), "Template excluded a current witness");
                }
            }
            check(budget.reservedBytes() == 0, "Replay workspace leak");
        }

        for (int variant = 0; variant < 5; variant++) {
            var changed = new ArrayList<>(recipes);
            Set<String> external = Set.of();
            if (variant == 0) changed.add(recipe("new_supplier", "fuel", 1, "ore", 2));
            if (variant == 1) changed.set(0, recipe("a", "ore", 3, "out", 2));
            if (variant == 2) external = Set.of("ore");
            if (variant == 3) changed.remove(0);
            if (variant == 4) changed.add(recipe("new_out_supplier", "fuel", 1, "out", 1));
            var budget = budget();
            try (var model = RecipeCountModel.forShell(changed, Map.of("out", BigInteger.valueOf(3)), Map.of("ore", 1L, "fuel", 5L), external, budget)) {
                if (variant == 3) budget.charge(budget.remainingWork());
                long before = budget.threadTicks(), service = budget.serviceTicks();
                var cuts = CountReceiptChecks.replay(cache, model, budget);
                check(cuts.size() == (variant == 3 ? 0 : 1), "Changed supply boundary was ignored: " + variant);
                // A changed ore coefficient need not change the output premise.
                // Extra unreferenced columns and exchanges of equal coefficients
                // leave the exact output axiom and all its coordinates intact.
                String surviving = variant == 4 ? "ore" : "out";
                boolean exact = model.constraints.get(model.rowKeys.indexOf(surviving)).equals(original.get(surviving));
                check((variant == 3 || exact) == (budget.threadTicks() == before) && budget.cacheAccessWork() > 0 &&
                        budget.serviceTicks() > service && budget.cachePreparationWork() == 0 && budget.failureDetail().isEmpty(),
                        "Incorrect order work for supply variant " + variant + ", exact=" + exact);
                if (variant != 3) check(cuts.get(0).row().equals(divide(model, surviving, 2).row()), "Wrong surviving template");
            }
            check(budget.reservedBytes() == 0, "Boundary replay leak");
        }

        // A large unrelated catalog must not invalidate a small, complete proof support.
        var large = new ArrayList<>(recipes);
        for (int i = 0; i < 1500; i++) large.add(recipe("noise_" + i, "input_" + i, 1, "output_" + i, 1));
        Collections.shuffle(large, random);
        var largeBudget = budget();
        try (var model = RecipeCountModel.forShell(large, Map.of("out", BigInteger.valueOf(3)), Map.of("ore", 11L), Set.of(), largeBudget)) {
            check(CountReceiptChecks.replay(cache, model, largeBudget).size() == 2, "Whole-model size blocked sparse template replay");
        }
        check(largeBudget.reservedBytes() == 0, "Large replay leak");

        // Both RHS values changed. The primary root can finish before any
        // branch requires a fresh consequence from either template.
        var before = cache.cacheMetrics();
        var reusedBudget = budget();
        try (var search = new IntegerCountSearch<>(compiler, "out", 4, Map.of("ore", 8L), Map.of(), Set.of(), Set.of(),
                false, false, reusedBudget, System.nanoTime())) {
            while (!search.prepare()) {}
            var after = cache.cacheMetrics();
            check(after.hits() == before.hits() && after.misses() == before.misses(),
                    "Admission solved a changed template");
            while (!search.step()) {}
            check(search.result() != null && search.result().status().executable(), "Deferred proofs lost a feasible assignment");
            PlanVerifier.verify(search.result());
        }
        check(reusedBudget.reservedBytes() == 0, "Count-stage template import leaked");

        var pool = Executors.newFixedThreadPool(4);
        try {
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < 32; i++) {
                int stock = i;
                futures.add(pool.submit(() -> {
                    var budget = budget();
                    try (var model = RecipeCountModel.forShell(recipes, Map.of("out", BigInteger.TEN), Map.of("ore", (long) stock), Set.of(), budget)) {
                        var cuts = CountReceiptChecks.replay(cache, model, budget);
                        check(cuts.size() == 2 && cuts.stream().anyMatch(cut -> cut.row().equals(divide(model, "ore", 2).row())), "Concurrent requests exchanged RHS");
                    }
                    check(budget.reservedBytes() == 0, "Concurrent replay leak");
                }));
            }
            for (var future : futures) future.get();
        } finally { pool.shutdownNow(); }

        var archive = Files.createTempFile("cgse-row-template-", ".bin");
        try {
            journal.write(archive);
            var replay = CountProof.read(archive);
            check(replay.derivations().size() == 240, "Missing current-RHS proofs");
            for (var proof : replay.derivations()) check(CountProof.verify(proof, 1_000_000) == CountProof.Verdict.VERIFIED, "Replayed proof does not derive current row");
        } finally { Files.delete(archive); }
        check(compiler.cacheMetrics().caches().get("count_row_template").estimatedBytes() > 0, "Template cache residency is invisible");
        System.out.println("Row templates: 120 inventory/demand permutations, changed/missing/new producers, 1502-variable support, 32 concurrent requests, production import and 240 proof replays passed");
    }

    private static void permutedParents() {
        var recipes = List.of(recipe("a", "ore", 2, "out", 2), recipe("b", "ore", 4, "out", 2));
        var compiler = new GraphCompiler<>(recipes);
        var budget = budget();
        try (var model = RecipeCountModel.create(compiler, "out", 3, Map.of("ore", 5L), Map.of(), Set.of(), Set.of(), false, budget)) {
            // (2a + 4b <= 5) + (-2a - 2b <= -3), divided by two, gives b <= 1.
            // Reordering a derivation must neither duplicate the reusable template
            // nor change the charged cost of rebuilding the same exact proof.
            int ore = model.rowKeys.indexOf("ore"), out = model.rowKeys.indexOf("out");
            int b = -1;
            for (int i = 0; i < model.recipes.size(); i++) if (model.recipes.get(i).id().equals("b")) b = i;
            check(ore >= 0 && out >= 0 && b >= 0, "Missing permutation control rows");
            var consequence = new ExactLinearProgram.Constraint(Map.of(b, BigInteger.ONE), BigInteger.ONE);
            long expectedWork = -1;
            for (int variant = 0; variant < 12; variant++) {
                var parents = new LinkedHashMap<Integer, BigInteger>();
                parents.put(variant % 2 == 0 ? ore : out, BigInteger.ONE);
                parents.put(variant % 2 == 0 ? out : ore, BigInteger.ONE);
                var cut = new CountLpLearning.Cut(consequence, variant % 3 == 0 ? Map.copyOf(parents) : parents, BigInteger.TWO);
                parents.clear();
                var cold = new CountRowTemplates();
                long started = budget.searchWork();
                RowTemplateChecks.offer(cold, model, model.constraints, cut, budget);
                long work = budget.searchWork() - started;
                check(cold.cacheMetrics().entries() == 1, "Caller mutation destroyed a captured derivation");
                if (expectedWork < 0) expectedWork = work;
                else check(work == expectedWork, "Parent order changed template construction cost");
                RowTemplateChecks.offer(compiler.rowTemplates, model, model.constraints, cut, budget);
                check(compiler.rowTemplates.cacheMetrics().entries() == 1, "Parent permutation duplicated a template");
                try { cut.parents().clear(); throw new AssertionError("Mutable proof parents"); }
                catch (UnsupportedOperationException expected) { /* owned immutable derivation */ }
            }
            var replay = CountReceiptChecks.replay(compiler.rowTemplates, model, budget);
            check(replay.size() == 1 && replay.get(0).row().equals(consequence), "Permuted derivation failed exact replay");
        }
        check(budget.reservedBytes() == 0, "Parent-order control leaked workspace");
    }

    private static CountLpLearning.Cut divide(RecipeCountModel<String> model, String key, long divisor) {
        int id = model.rowKeys.indexOf(key);
        var source = model.constraints.get(id);
        var d = BigInteger.valueOf(divisor);
        Map<Integer, BigInteger> terms = new TreeMap<>();
        source.terms().forEach((i, a) -> terms.put(i, a.divide(d)));
        var qr = source.upper().divideAndRemainder(d);
        var bound = qr[1].signum() < 0 ? qr[0].subtract(BigInteger.ONE) : qr[0];
        return new CountLpLearning.Cut(new ExactLinearProgram.Constraint(terms, bound), Map.of(id, BigInteger.ONE), d);
    }
    private static boolean holds(ExactLinearProgram.Constraint row, BigInteger[] values) {
        var sum = BigInteger.ZERO;
        for (var term : row.terms().entrySet()) sum = sum.add(term.getValue().multiply(values[term.getKey()]));
        return sum.compareTo(row.upper()) <= 0;
    }
    private static GraphRecipe<String> recipe(String id, String input, long amount, String output, long produced) {
        return new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>(input, amount)), Map.of(output, produced));
    }
    private static PlanningBudget budget() { return new PlanningBudget(0, 4_000_000, 128L << 20, () -> false, System::nanoTime); }
    private static void check(boolean value, String message) { if (!value) throw new AssertionError(message); }
}
