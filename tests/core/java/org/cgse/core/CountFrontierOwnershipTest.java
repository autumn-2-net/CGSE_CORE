// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** A live frontier consumes changed proof revisions without paying twice for validation. */
public final class CountFrontierOwnershipTest {
    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    private static GraphRecipe<String> one(String id, String in, String out) {
        return new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>(in, 1)), Map.of(out, 1L));
    }

    private static CountConflict floor(int recipes, int boost) {
        Map<Integer, BigInteger> row = new LinkedHashMap<>();
        for (int i = 0; i < recipes; i++) row.put(i, BigInteger.valueOf(i == 0 ? 1 + boost : 1));
        // A0 to G crosses nine required layers. Any nonnegative boost still
        // makes a weighted total of at most eight impossible.
        return new CountConflict(List.of(new ExactLinearProgram.Constraint(row, BigInteger.valueOf(8))));
    }

    private static void exchange() {
        var b = new PlanningBudget(0, 40_000_000, 40_000_000, 8192, 256L << 20, () -> false, System::nanoTime);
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
            try (var model = RecipeCountModel.create(full, "G", 1, stock, Map.of(), Set.of(), Set.of(), true, b);
                 var pool = new CountConflictPool(b)) {
                var exchange = proofs.connect(model, pool);
                exchange.receive();
                check(pool.snapshot().size() == 16, "first read did not import the comparison facts");
                long previous = pool.revision();
                long first = b.searchWork();
                exchange.receive();
                exchange.receive();
                check(pool.revision() == previous && b.searchWork() == first,
                        "Same ordered proof payload translated twice without a change");
                previous = pool.revision();
                proofs.publish(proofs.model, List.of(floor(18, 16)));
                exchange.receive();
                check(pool.revision() > previous && pool.snapshot().size() == 17,
                        "Changed revision never reached the retained consumer");
            }
            try (var counts = new IntegerCountSearch<>(full, "G", 1, stock, Map.of(),
                    Set.of(), Set.of(), false, true, b, 1234L, proofs)) {
                check(counts.prepare() && counts.admitted(), "missing primary model");
                while (!counts.step()) b.charge(1);
                var plan = counts.result();
                check(!counts.infeasible() && plan != null && plan.status().executable() &&
                        plan.initial().equals(stock) && plan.patternTimesExact().size() == 9,
                        "A translated floor cut the only feasible fuel allocation");
                PlanVerifier.verify(plan);
            }
        }
        check(b.reservedBytes() == 0, "exchange leak " + b.reservedBytes());
    }

    private static void validation() {
        var b = new PlanningBudget(0, 1_000_000, 1_000_000, 8192, 64L << 20, () -> false, System::nanoTime);
        var c = new GraphCompiler<>(List.of(one("a", "ore", "T"), one("b", "ore", "T")));
        try (var views = new GraphStockViewPortfolio<>(c, "T", 1, Map.of("ore", 1L), Set.of(), Map.of(), Set.of(),
                false, true, CatalystPolicy.STOCK, b, 1234L)) {
            var used = new java.util.HashSet<Integer>();
            for (long cost : new long[]{300_000, 350_000}) {
                while (!views.step()) {}
                int source = views.proposalView();
                check(used.add(source), "Expensive validation starved a ready sibling");
                PlanVerifier.verify(views.result());
                b.charge(cost);
                views.feedback(CandidateFeedback.INCONCLUSIVE);
                long charged = b.searchWork();
                long before = views.searchWork();
                views.validationTicks(source, cost * PlanningBudget.WORK_SCALE);
                check(b.searchWork() == charged && views.searchWork() - before == cost,
                        "Validation work must reach the origin exactly once");
            }
            while (!views.step()) {}
            check(views.result() != null && used.add(views.proposalView()), "Sibling candidates did not survive handoff");
            PlanVerifier.verify(views.result());
        } finally {
            check(b.reservedBytes() == 0, "view leak " + b.reservedBytes());
        }
    }

    public static void main(String[] args) {
        exchange();
        validation();
    }
}
