// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import static java.math.BigInteger.*;

/** The proof producer owns the inference. A later writer may only copy a receipt. */
public final class CountSessionEvidenceTest {
    private static final long MEMORY = 16L << 20;

    private static PlanningBudget budget(long work, long write) {
        return new PlanningBudget(0, work, 100_000, write, MEMORY, () -> false, System::nanoTime);
    }

    private static GraphRecipe<String> make(String id, String from, int count, String to) {
        return new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>(from, count)), Map.of(to, 1L));
    }

    public static void main(String[] args) {
        for (boolean reversed : List.of(false, true)) joint(reversed);
        foreignScope();
        preferCompleteReceipt();
        chain();
        production();
    }

    private static void joint(boolean reversed) {
        var recipes = new ArrayList<>(List.of(make("a", "ore", 2, "plate"),
                make("b", "ore", 2, "plate"), make("c", "ore", 2, "plate")));
        if (reversed) Collections.reverse(recipes);
        var owner = budget(100_000, 0);
        var cache = new CountSessions();
        var guard = new CountConflict(List.of(new ExactLinearProgram.Constraint(
                Map.of(0, ONE.negate(), 1, ONE.negate(), 2, ONE.negate()), TWO.negate())));
        try (var model = RecipeCountModel.forShell(recipes, Map.of("plate", ONE),
                Map.of("ore", 3L), Set.of(), owner)) {
            var evidence = CountSessionBudgetTest.evidence(model, guard);
            var refused = budget(1, 0);
            refused.charge(1);
            cache.remember(model, evidence, refused);
            if (cache.cacheMetrics().entries() != 0 || refused.cachePreparationWork() != 0)
                throw new AssertionError("write without an allocation");
            var write = budget(1, 1_000);
            write.charge(1);
            cache.remember(model, evidence, write);
            if (write.searchWork() != 1 || write.cachePreparationWork() == 0 || write.workRejected())
                throw new AssertionError("second solve at publication");
            var read = budget(1, 0);
            read.charge(1);
            var journal = new CountProof.Journal(1L << 20);
            read.proofJournal(journal);
            var result = CountReceiptChecks.replay(cache, model, read);
            if (!result.equals(List.of(guard)) || read.workRejected() || read.searchWork() != 1 ||
                    read.cachePreparationWork() != 0 || read.cacheAccessWork() == 0 || read.reservedBytes() != 0)
                throw new AssertionError("equivalent receipt paid again");
            if (journal.entries().size() != 1) throw new AssertionError("missing original evidence");
            var proof = journal.entries().get(0);
            if (proof.axioms().size() != 1 || proof.forbidden().get(0).size() != 1 ||
                    CountProof.verify(proof, 100_000) != CountProof.Verdict.VERIFIED)
                throw new AssertionError("opposite pair was not independently replayable");

            var other = new CountSessions();
            try (var funded = RecipeCountModel.forShell(recipes, Map.of("plate", ONE),
                    Map.of("ore", 4L), Set.of(), owner)) {
                other.remember(funded, evidence, budget(1, 1_000));
                if (other.cacheMetrics().entries() != 0 || !CountReceiptChecks.replay(cache, funded, read).isEmpty())
                    throw new AssertionError("rewrapped a receipt with unrelated premises");
            }
        }
        if (owner.reservedBytes() != 0) throw new AssertionError("joint model leaked");
    }

    private static void foreignScope() {
        var owner = budget(100_000, 0);
        try (var model = RecipeCountModel.forShell(List.of(make("press", "ore", 1, "plate")),
                Map.of("plate", ONE), Map.of("ore", 1L), Set.of(), owner)) {
            var cache = new CountSessions();
            var external = CountConflict.bound(0, ZERO, false);
            var rows = new ArrayList<>(model.constraints);
            rows.add(external);
            try (var pass = new CountBounds(1, rows, owner, rows.size())) {
                while (!pass.step()) {}
                if (!pass.blocked()) throw new AssertionError("extra cut must close this box");
                cache.remember(model, pass.evidence(), budget(1, 1_000));
            }
            try (var pass = new CountBounds(1, model.constraints, owner, model.constraints.size())) {
                pass.learnGlobal(List.of(external));
                while (!pass.step()) {}
                if (!pass.blocked()) throw new AssertionError("local implication must close the pass");
                cache.remember(model, pass.evidence(), budget(1, 1_000));
            }
            if (cache.cacheMetrics().entries() != 0 || !CountReceiptChecks.replay(cache, model, owner).isEmpty())
                throw new AssertionError("an execution-local row became a material proof");
        }
        if (owner.reservedBytes() != 0) throw new AssertionError("local model leaked");
    }

    private static void preferCompleteReceipt() {
        var owner = budget(100_000, 10_000);
        var recipes = CountSessionBudgetTest.RECIPES;
        var cache = new CountSessions();
        try (var model = CountSessionBudgetTest.model(owner, 2);
             var reversed = RecipeCountModel.forShell(List.of(recipes.get(1), recipes.get(0)),
                     Map.of("goal", ONE), Map.of("ore", 2L, "dust", 3L), Set.of(), owner)) {
            var guard = CountSessionBudgetTest.conflict(model);
            // At index 0 these are two different recipes. The most recent
            // entry would require translation before use in the old order.
            cache.remember(model, CountSessionBudgetTest.evidence(model, guard), owner);
            cache.remember(reversed, CountSessionBudgetTest.evidence(reversed, guard), owner);
            var read = budget(1, 0);
            read.charge(1);
            if (!CountReceiptChecks.replay(cache, model, read).contains(guard) || read.workRejected() || read.reservedBytes() != 0)
                throw new AssertionError("newer translated entry displaced an exact hit");
        }
        try (var shortfall = RecipeCountModel.forShell(recipes, Map.of("goal", TWO),
                Map.of("ore", 2L, "dust", 0L), Set.of(), owner)) {
            var ordered = new CountSessions();
            var root = new CountConflict(List.of());
            var guard = CountSessionBudgetTest.conflict(shortfall);
            ordered.remember(shortfall, CountSessionBudgetTest.evidence(shortfall, root), owner);
            ordered.remember(shortfall, CountSessionBudgetTest.evidence(shortfall, guard), owner);
            var read = budget(1, 0);
            read.charge(1);
            if (!CountReceiptChecks.replay(ordered, shortfall, read).equals(List.of(root)) || read.workRejected())
                throw new AssertionError("a newer conditional exclusion hid a complete root proof");
        }
        if (owner.reservedBytes() != 0) throw new AssertionError("entry selection leaked");
    }

    private static void chain() {
        var recipes = new ArrayList<GraphRecipe<String>>();
        for (int i = 0; i < 24; i++) recipes.add(make("r" + i, "m" + i, 1, "m" + (i + 1)));
        var owner = budget(100_000, 0);
        try (var model = RecipeCountModel.forShell(recipes, Map.of("m24", ONE),
                Map.of("m0", 2L), Set.of(), owner)) {
            var clause = new CountConflict(List.of(CountConflict.bound(23, valueOf(3), true)));
            var evidence = CountSessionBudgetTest.evidence(model, clause);
            var cache = new CountSessions();
            // Linear copy room cannot afford trial removals followed by
            // fresh propagations of the entire material chain.
            var writer = budget(1, 16L * recipes.size());
            writer.charge(1);
            cache.remember(model, evidence, writer);
            if (writer.workRejected() || writer.cachePreparationWork() == 0 || writer.peakBytes() != 0)
                throw new AssertionError("unexpected publication cost");
            var reader = budget(1, 0);
            reader.charge(1);
            var imported = CountReceiptChecks.replay(cache, model, reader);
            if (!imported.equals(List.of(clause))) throw new AssertionError("lost transitive premises");
            CountSessionBudgetTest.verified(model, imported);
        }
        if (owner.reservedBytes() != 0) throw new AssertionError("chain model leaked");
    }

    private static void production() {
        long cold = -1;
        for (long write : new long[]{0, 16_384}) {
            var compiler = new GraphCompiler<>(List.of(make("press", "ore", 1, "plate")));
            long first = solve(compiler, write, 10_000);
            if (cold >= 0 && cold != first) throw new AssertionError("retention changed cold search");
            cold = first;
            long repeated = solve(compiler, 0, first);
            if ((write > 0) != (compiler.countSessions.cacheMetrics().entries() > 0) ||
                    (write > 0) != (repeated < first))
                throw new AssertionError("published receipt did not bypass the cold branch");
        }
    }

    private static long solve(GraphCompiler<String> compiler, long write, long work) {
        var account = budget(work, write);
        try (var search = new IntegerCountSearch<>(compiler, "plate", 1, Map.of(), Map.of(), Set.of(),
                Set.of(), false, false, account, 0)) {
            while (!search.step()) {}
            if (!search.infeasible() || search.result() != null) throw new AssertionError("lost shortage");
        }
        if (account.reservedBytes() != 0 || account.workRejected()) throw new AssertionError("production leak");
        return account.searchWork();
    }
}
