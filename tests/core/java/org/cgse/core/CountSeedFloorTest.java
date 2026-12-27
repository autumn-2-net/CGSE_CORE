// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import static java.math.BigInteger.*;

/** Independent checks of startup cuts, grouped count floors and physical purchase plans. */
public final class CountSeedFloorTest {
    private static int checks;

    public static void main(String[] args) {
        seedConditions();
        supply();
        groupedCounts();
        System.out.println("CountSeedFloorTest PASS: " + checks + " checks");
    }

    private static void seedConditions() {
        var self = r("grow", Map.of("A", 1L, "B", 1L), Map.of("A", 2L));
        var finish = r("finish", Map.of("A", 1L), Map.of("T", 1L));
        var direct = r("direct", Map.of("ore", 1L), Map.of("A", 1L));
        var neutral = r("convert", Map.of("A", 1L), Map.of("B", 1L));
        var link = r("input", Map.of("C", 1L), Map.of("B", 1L));
        var back = r("back", Map.of("A", 1L), Map.of("C", 1L));
        var tool = new GraphRecipe<>("config", "config", List.of(new GraphRecipe.Slot<>("A", 1, 0, true, true)),
                Map.of("A", 2L));
        for (int i = 0; i < 8; i++) {
            for (var option : List.of(List.of(self, finish), List.of(self, finish, direct),
                    List.of(self, finish, neutral), List.of(self, finish, link, back), List.of(tool, finish))) {
                var list = new ArrayList<>(option);
                Collections.shuffle(list, new Random(i));
                var compiler = new GraphCompiler<>(list);
                var expected = list.size() == 2 && list.contains(self);
                checkFloor(compiler, Map.of("A", 2L), Set.of(), expected);
                checkFloor(compiler, Map.of(), Set.of(), false);
                checkFloor(compiler, Map.of("A", 2L), Set.of("A"), false);
                checkFloor(compiler, Map.of("A", 2L), Set.of(), expected);
            }
        }
        checkFloor(new GraphCompiler<>(List.of(self, finish), GraphMode.ACYCLIC, null), Map.of("A", 1L), Set.of(), false);
        checkFloor(new GraphCompiler<>(List.of(self, finish), GraphMode.FULL, List.of(self, finish, direct)),
                Map.of("A", 1L), Set.of(), false);
    }

    private static void checkFloor(GraphCompiler<String> compiler, Map<String, Long> stock, Set<String> external,
                                   boolean expected) {
        var budget = budget();
        try (var model = RecipeCountModel.forProofs(compiler, "T", 1, stock, Map.of(), external, Set.of(), true, budget)) {
            check(model != null && model.goal("A").signum() == 0, "Seed leaked across requests");
            try (var cut = new CountSeedFloor<>(model, compiler, budget)) {
                while (!cut.step()) {}
            }
            check(model.goal("A").equals(expected ? ONE : ZERO), "Wrong end balance " + compiler.catalog());
            if (expected) {
                int row = model.rowKeys.indexOf("A");
                check(model.constraints.get(row).upper().equals(valueOf(stock.get("A") - 1)), "Row and goal disagree");
            }
        }
        check(budget.reservedBytes() == 0, "Seed storage leaked");
    }

    private static void supply() {
        var rules = List.of(r("grow", Map.of("A", 1L, "ore", 1L), Map.of("A", 2L)),
                r("finish", Map.of("A", 1L), Map.of("T", 1L)));
        var compiler = new GraphCompiler<>(rules);
        for (boolean preserve : new boolean[]{true, false, true}) {
            for (long ore : new long[]{1, 2, 0}) {
                var stock = Map.of("A", 2L, "ore", ore);
                // One net A per growth. Three deliveries spend three A.
                // Grow once if draining A is allowed, twice if the last A must remain.
                long debt = (preserve ? 2L : 1L) - ore;
                var budget = budget();
                try (var attempt = new CountSupplySearch<>(compiler, "T", 3, stock, Set.of(), preserve, budget, 0)) {
                    while (!attempt.step()) {}
                    check(attempt.blocked() == (debt > 0), "Bad startup shortage " + budget.diagnostics());
                    var plan = attempt.result();
                    check(plan != null && plan.missingExact().equals(debt > 0 ? Map.of("ore", valueOf(debt)) : Map.of()),
                            "Bad ore debit " + budget.diagnostics());
                    PlanVerifier.verify(plan.fundedForVerification());
                    PlanVerifier.verifyRuntimeInventory(plan.fundedForVerification());
                }
                check(budget.reservedBytes() == 0, "Unreleased proposal");
            }
        }
    }

    private static void groupedCounts() {
        // Generate an integer solution before constructing inequalities.
        // Variables 0 and 1 always have the same column, and variable 0
        // can have zero runs when the minimum for their sum is positive.
        var random = new Random(912723L);
        for (int n = 0; n < 144; n++) {
            int variables = 3 + random.nextInt(6);
            BigInteger[] counts = new BigInteger[variables];
            for (int v = 0; v < variables; v++) counts[v] = valueOf(v == 0 ? 0 : random.nextInt(7));
            counts[1] = ONE.shiftLeft(n % 11 == 0 ? 72 : 1);
            var rows = new ArrayList<ExactLinearProgram.Constraint>();
            rows.add(new ExactLinearProgram.Constraint(Map.of(0, ONE.negate(), 1, ONE.negate()), counts[1].negate()));
            for (int r = 0; r < 7; r++) {
                var terms = new LinkedHashMap<Integer, BigInteger>();
                var b = valueOf(random.nextInt(3));
                for (int v = 0; v < variables; v++) {
                    var a = v == 1 ? terms.getOrDefault(0, ZERO) : valueOf(random.nextInt(7) - 3);
                    if (a.signum() != 0) terms.put(v, a);
                    b = b.add(a.multiply(counts[v]));
                }
                rows.add(new ExactLinearProgram.Constraint(terms, b));
            }
            Collections.shuffle(rows, random);
            var budget = budget();
            try (var supply = new CountSupplyBounds(variables, rows, budget, 100_000)) {
                while (!supply.step()) {}
                var floors = supply.groupedFloors();
                check(!supply.blocked() && floors != null && floors[1] == null, "Invalid equivalent columns");
                try (var exact = CountBounds.groupedPropagation(floors, rows, budget)) {
                    while (!exact.step()) {}
                    check(!exact.blocked(), "Lost an integer witness on trial " + n);
                }
            }
            check(budget.reservedBytes() == 0, "Grouped propagation leaked");
        }
    }

    private static PlanningBudget budget() {
        return new PlanningBudget(0, 1_000_000, 1_000_000, 1_000_000, 32L << 20, () -> false, System::nanoTime, true);
    }

    private static GraphRecipe<String> r(String id, Map<String, Long> in, Map<String, Long> out) {
        return new GraphRecipe<>(id, id, in.entrySet().stream()
                .map(e -> new GraphRecipe.Slot<>(e.getKey(), e.getValue())).toList(), out);
    }

    private static void check(boolean condition, String message) {
        checks++;
        if (!condition) throw new AssertionError(message);
    }
}
