// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import static java.math.BigInteger.*;
import static org.cgse.core.CountProof.Verdict.*;

/** Recipe ordinals are those of the trusted catalog, not the active sparse view. */
public final class BoundCatalogRootTest {
    private static final long WORK = 1_000_000;

    private static GraphRecipe<String> recipe(String name, String output) {
        return new GraphRecipe<>(name, name, List.of(new GraphRecipe.Slot<>("A", 2, 0, false, false)),
                Map.of(output, 1L));
    }

    private static void check(boolean value, Object detail) {
        if (!value) throw new AssertionError(detail);
    }

    private static void run(boolean binary, GraphMode mode) {
        var b = new PlanningBudget(0, WORK, WORK, 8192, 8L << 20, () -> false, System::nanoTime, true);
        var j = new CountProof.Journal(128L << 10);
        b.proofJournal(j);
        var templates = List.of(recipe("irrelevant", "s"), recipe("selected", "T"));
        var compiler = new GraphCompiler<>(List.of(templates.get(1)), mode, templates);
        var force = new ExactLinearProgram.Constraint(Map.of(0, ONE.negate()), ONE.negate());
        var limit = new ExactLinearProgram.Constraint(Map.of(0, TWO), ONE);
        var rows = List.of(force, limit);
        var lo = new BigInteger[] { ZERO };
        var hi = new BigInteger[] { binary ? ONE : valueOf(8) };
        try (var model = RecipeCountModel.create(compiler, "T", 1, Map.of("A",1L),
                Map.of(), Set.of(), Set.of(), false, b);
             var views = CountModelViews.create(rows, lo, hi, b);
             var search = new CountViewSearch(views, b)) {
            check(views.source(views.original()) == null, "unbound matrix");
            views.retainTemplates(Objects.requireNonNull(model));
            search.mode(CountPortfolioPolicy.Mode.PROOF);
            search.resume(50000);
            while (!search.step()) {}
            check(search.infeasible(), b.diagnostics());
        }
        check(b.reservedBytes() == 0, b.diagnostics());
        var constraints = List.of(CountProof.row(force), CountProof.row(limit),
                new CountProof.Row(Map.of(0, ONE.negate()), ZERO), new CountProof.Row(Map.of(0, ONE), hi[0]));
        var ids = new CountRootProof.Coordinates(mode, List.of(1));
        var expected = new CountRootProof.Target(ids, constraints);
        var replay = CountProof.replay(expected, j, WORK);
        check(replay.verdict() == VERIFIED, replay + " " + j.entries() + b.diagnostics());
        check(CountRootProof.verify(expected, replay.evidence(), WORK) == VERIFIED, replay);
        var sparseIds = new CountRootProof.Coordinates(mode, List.of(0));
        check(CountProof.verify(new CountRootProof.Target(sparseIds, constraints), j, WORK) == INVALID, replay);
        check(CountProof.verify(new CountRootProof.Target(ids, constraints.subList(0, 3)), j, WORK) == INVALID, replay);
    }

    public static void main(String[] args) {
        for (var mode : GraphMode.values()) {
            run(true, mode);
            run(false, mode);
        }
    }
}
