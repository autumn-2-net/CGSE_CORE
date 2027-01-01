// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import static java.math.BigInteger.*;

/** An optional reconstruction cannot consume the admission of another receipt or the original tree. */
public final class CountFactReplayTest {
    private static final long MEMORY = 16L << 20;

    private static PlanningBudget budget(long work, long writes) {
        return new PlanningBudget(0, work, 100_000, writes, MEMORY, () -> false, System::nanoTime);
    }

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    private static GraphRecipe<String> recipe(String id, Map<String, Long> inputs, Map<String, Long> outputs) {
        var slots = new ArrayList<GraphRecipe.Slot<String>>();
        new TreeMap<>(inputs).forEach((k, v) -> slots.add(new GraphRecipe.Slot<>(k, v)));
        return new GraphRecipe<>(id, id, slots, new TreeMap<>(outputs));
    }

    private static void guard(GraphCompiler<String> compiler, RecipeCountModel<String> model, String id, int min,
                              PlanningBudget owner) {
        int column = model.recipes.stream().map(GraphRecipe::id).toList().indexOf(id);
        var conflict = new CountConflict(List.of(CountConflict.bound(column, valueOf(min), true)));
        compiler.countSessions.remember(model, CountSessionBudgetTest.evidence(model, conflict), owner);
        check(compiler.countSessions.cacheMetrics().entries() == 1, "Missing source guard");
    }

    private static void half(GraphCompiler<String> compiler, RecipeCountModel<String> model, String material,
                             PlanningBudget owner) {
        int id = model.rowKeys.indexOf(material);
        var row = model.constraints.get(id);
        Map<Integer, BigInteger> terms = new TreeMap<>();
        row.terms().forEach((k, v) -> terms.put(k, v.divide(TWO)));
        var divided = new ExactLinearProgram.Constraint(terms, row.upper().shiftRight(1));
        RowTemplateChecks.offer(compiler.rowTemplates, model, model.constraints,
                new CountLpLearning.Cut(divided, Map.of(id, ONE), TWO), owner);
    }

    private static CountProof.Journal journal(PlanningBudget budget) {
        var journal = new CountProof.Journal(1L << 20);
        budget.proofJournal(journal);
        return journal;
    }

    private static void verify(CountProof.Journal journal, int guards, int cuts) {
        var transferred = journal.entries().stream().filter(p -> p.scope().equals("reused_count_support")).toList();
        var materials = journal.derivations().stream().filter(p -> p.scope().equals("current_inventory_template")).toList();
        check(transferred.size() == guards && materials.size() == cuts, "Wrong proofs selected");
        for (var proof : transferred) check(proof.variables() == 2 &&
                CountProof.verify(proof, 100_000) == CountProof.Verdict.VERIFIED, "Incorrect guard");
        for (var proof : materials) check(proof.variables() == 2 &&
                CountProof.verify(proof, 100_000) == CountProof.Verdict.VERIFIED, "Incorrect consequence");
    }

    private static void prepare(GraphCompiler<String> compiler, Map<String, Long> stock, int cap, int guards, int cuts) {
        var b = budget(cap, 0);
        var journal = journal(b);
        try (var search = new IntegerCountSearch<>(compiler, "out", 3, stock, Map.of(), Set.of(), Set.of(),
                false, false, b, System.nanoTime())) {
            while (!search.prepare()) {}
            check(search.admitted() && !search.infeasible() && b.searchWork() == 3 &&
                    b.compilationWork() == 0 && b.cacheAccessWork() > 0, "Cold admission changed at " + cap);
            check(journal.entries().size() == guards && journal.derivations().size() == cuts,
                    "An approximate match ran during admission");
            verify(journal, guards, cuts);
        }
        check(b.reservedBytes() == 0, "Abandoned replay held workspace");
    }

    // The old reduced guard a >= 6 needs a new proof now that b can consume ore.
    // The output row still matches. The old ore bound does not.
    private static long simple(boolean session, List<String> order) {
        var compiler = new GraphCompiler<>(List.of(
                recipe("a", Map.of("ore", 2L), Map.of("out", 2L)),
                recipe("b", Map.of("ore", 4L, "tax", 1L), Map.of("out", 2L))));
        var owner = budget(100_000, 16_384);
        var stock = Map.of("ore", 11L);
        if (session) try (var model = RecipeCountModel.create(compiler, "out", 3, stock,
                Map.of(), Set.of(), Set.of("b"), false, owner)) {
            guard(compiler, model, "a", 6, owner);
        }
        try (var old = RecipeCountModel.create(compiler, "out", 3, Map.of("ore", 5L),
                Map.of(), Set.of(), Set.of(), false, owner)) {
            for (String material : order) half(compiler, old, material, owner);
        }
        try (var current = RecipeCountModel.create(compiler, "out", 3, stock, Map.of(), Set.of(), Set.of(), false, owner)) {
            check(current.recipes.size() == 2 && compiler.rowTemplates.cacheMetrics().entries() == order.size(),
                    "Missing source templates or current columns");
        }
        check(owner.reservedBytes() == 0, "Source workspace leaked");
        // At 19 and 33 the old eager reconstruction exhausted admission. At the
        // adjacent grants it could either skip the same work or lose the receipt.
        int hits = order.contains("out") ? 1 : 0;
        for (int cap : new int[]{3, 18, 19, 20, 32, 33, 34, 50}) prepare(compiler, stock, cap, 0, hits);
        var b = budget(250, 0);
        var journal = journal(b);
        try (var search = new IntegerCountSearch<>(compiler, "out", 3, stock, Map.of(), Set.of(), Set.of(),
                false, false, b, System.nanoTime())) {
            while (!search.step()) {}
            var plan = search.result();
            check(plan != null && plan.patternTimesExact().equals(Map.of("a", TWO)), "Lost the cold witness");
            PlanVerifier.verify(plan);
            PlanVerifier.verifyRuntimeInventory(plan);
            verify(journal, 0, hits);
        }
        check(b.reservedBytes() == 0 && b.compilationWork() == 0, "Unexpected workspace or compilation");
        return b.searchWork();
    }

    private static void movedAxioms(boolean extraColumn) {
        var compiler = new GraphCompiler<>(List.of(
                recipe("a", Map.of("ore", 2L), Map.of("out", 2L)),
                recipe("b", Map.of("dust", 2L), Map.of("out", 2L))));
        var owner = budget(100_000, 16_384);
        var stock = Map.of("ore", 11L, "dust", 5L);
        // Either add an unrelated column or insert an unrelated material row
        // before dust. All the coordinates actually cited by the cut survive.
        try (var old = RecipeCountModel.create(compiler, "out", 3, stock, Map.of(),
                extraColumn ? Set.of() : Set.of("ore"), extraColumn ? Set.of("b") : Set.of(), false, owner)) {
            half(compiler, old, extraColumn ? "ore" : "dust", owner);
        }
        try (var current = RecipeCountModel.create(compiler, "out", 3, stock, Map.of(), Set.of(), Set.of(), false, owner)) {
            guard(compiler, current, "b", 3, owner);
        }
        check(owner.reservedBytes() == 0, "Axiom source leaked");
        prepare(compiler, stock, 3, 1, 1);
    }

    private static void permutedSupport(boolean symmetric) {
        var a = recipe("a", Map.of("ore", 2L), Map.of("out", 2L));
        var b = recipe("b", Map.of("ore", 2L), Map.of("out", 2L));
        var c = recipe("c", Map.of("dust", 2L), Map.of("out", 2L));
        var compiler = new GraphCompiler<>(List.of(a, c, b));
        var owner = budget(100_000, 16_384);
        var stock = Map.of("ore", 3L, "dust", 2L);
        var clause = symmetric ? new ExactLinearProgram.Constraint(Map.of(0, ONE.negate(), 2, ONE.negate()), TWO.negate())
                : CountConflict.bound(0, TWO, true);
        var guard = new CountConflict(List.of(clause));
        try (var old = symmetric ? RecipeCountModel.forShell(List.of(b, c, a), Map.of("out", ONE), stock, Set.of(), owner)
                : RecipeCountModel.create(compiler, "out", 1, stock, Map.of(), Set.of(), Set.of("c"), false, owner)) {
            compiler.countSessions.remember(old, CountSessionBudgetTest.evidence(old, guard), owner);
            half(compiler, old, "ore", owner);
        }
        try (var current = RecipeCountModel.create(compiler, "out", 1, stock, Map.of(), Set.of(), Set.of(), false, owner)) {
            var read = budget(1, 0);
            read.charge(1);
            var matches = compiler.countSessions.reuse(current, read, hint -> {
                throw new AssertionError("Unchanged exclusion was marked for translation");
            });
            check(matches.equals(List.of(guard)) && !read.workRejected() && read.reservedBytes() == 0,
                    "Unchanged guard not transferable");
        }
        check(owner.reservedBytes() == 0, "Support source leaked");
        var read = budget(100, 0);
        var journal = journal(read);
        try (var search = new IntegerCountSearch<>(compiler, "out", 1, stock, Map.of(), Set.of(), Set.of(),
                false, false, read, System.nanoTime())) {
            while (!search.prepare()) {}
            check(journal.entries().size() == 1 && journal.derivations().size() == (symmetric ? 1 : 0),
                    "A guard and its supporting row can move independently");
            var proof = journal.entries().get(0);
            check(proof.variables() == 3 && proof.forbidden().equals(List.of(List.of(CountProof.row(clause)))) &&
                    CountProof.verify(proof, 100_000) == CountProof.Verdict.VERIFIED, "Wrong support permutation");
            if (symmetric) check(CountProof.verify(journal.derivations().get(0), 100_000) == CountProof.Verdict.VERIFIED,
                    "Equal-weight swap changed an axiom");
        }
        check(read.reservedBytes() == 0, "Support transfer leaked");
    }

    private static void branch(boolean material, boolean session) {
        var compiler = new GraphCompiler<>(List.of(
                recipe("seed", Map.of("tax", 1L), Map.of("x", 1L)),
                recipe("a", Map.of("ore", 2L, "x", 1L), Map.of("out", 2L, "x", 1L))));
        var owner = budget(100_000, 16_384);
        try (var old = RecipeCountModel.create(compiler, "x", 1, Map.of("tax", 1L), Map.of(), Set.of(), Set.of(),
                false, owner)) {
            guard(compiler, old, "seed", 2, owner);
        }
        try (var old = RecipeCountModel.create(compiler, "out", 1, Map.of("ore", 13L, "tax", 1L),
                Map.of(), Set.of(), Set.of(), false, owner)) {
            var row = new ExactLinearProgram.Constraint(Map.of(0, ONE, 1, ONE), valueOf(7));
            var parents = Map.of(old.rowKeys.indexOf("ore"), ONE, old.rowKeys.indexOf("tax"), TWO);
            RowTemplateChecks.offer(compiler.rowTemplates, old, old.constraints,
                    new CountLpLearning.Cut(row, parents, TWO), owner);
        }
        check(owner.reservedBytes() == 0, "Split source leaked");
        // Exercise a real count split before the optional original-state scout
        // finishes. Keep the same LP portfolio in all four ablations.
        var disabled = new HashSet<String>();
        for (var kind : CountAlgorithm.values())
            if (kind != CountAlgorithm.PRIMARY && kind != CountAlgorithm.LP && kind != CountAlgorithm.EXACT)
                disabled.add(kind.id);
        if (!material) disabled.add(CountFactReplay.MATERIAL);
        if (!session) disabled.add(CountFactReplay.SESSION);
        var b = budget(100_000, 0).disableAlgorithms(disabled);
        var journal = journal(b);
        b.enableAlgorithmMetrics();
        try (var search = new IntegerCountSearch<>(compiler, "out", 1, Map.of("ore", 11L, "tax", 1L),
                Map.of(), Set.of(), Set.of(), false, false, b, System.nanoTime())) {
            while (!search.prepare()) {}
            verify(journal, 0, 0);
            while (!search.step()) {}
            check(search.result() != null, "Lost the scheduled seed");
            PlanVerifier.verify(search.result());
            PlanVerifier.verifyRuntimeInventory(search.result());
        }
        check(b.reservedBytes() == 0, "Split workspace leaked");
        var costs = b.algorithmMetrics().algorithms();
        for (String id : List.of(CountFactReplay.MATERIAL, CountFactReplay.SESSION))
            check(disabled.contains(id) ? !costs.containsKey(id) : costs.containsKey(id) && costs.get(id).searchTicks() > 0,
                    "Missing or misattributed proof cost for " + id);
        verify(journal, session ? 1 : 0, material ? 1 : 0);
        if (material) check(journal.derivations().stream().anyMatch(p -> p.scope().equals("current_inventory_template") &&
                p.steps().get(p.steps().size() - 1).consequence().equals(
                        new CountProof.Row(Map.of(0, ONE, 1, ONE), valueOf(6)))), "Stale ore bound");
        if (session) check(journal.entries().stream().anyMatch(p -> p.scope().equals("reused_count_support") &&
                p.forbidden().equals(List.of(List.of(new CountProof.Row(Map.of(1, ONE.negate()), TWO.negate()))))),
                "Stale seed column");
    }

    public static void main(String[] args) {
        long cold = simple(false, List.of());
        for (var order : List.of(List.of("out"), List.of("ore"), List.of("ore", "out"), List.of("out", "ore")))
            for (boolean session : List.of(false, true))
                check(simple(session, order) == cold, "A redundant rule consumed search");
        for (boolean extra : List.of(false, true)) movedAxioms(extra);
        for (boolean symmetric : List.of(false, true)) permutedSupport(symmetric);
        for (boolean material : List.of(false, true)) for (boolean session : List.of(false, true))
            branch(material, session);
    }
}
