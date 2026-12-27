// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;

/** A restricted terminal proposal must not change another view, the full proof rows or cached bindings. */
public final class CountDemandTerminalIsolationTest {
    private static final Map<String, Long> STOCK = Map.of("T", 4L);
    private static final Set<String> TERMS = Set.of("A", "B");

    public static void main(String[] args) {
        for (boolean reverse : List.of(false, true)) {
            var a = rule("A", 2);
            var b = rule("B", 3);
            var compiler = new GraphCompiler<>(reverse ? List.of(b, a) : List.of(a, b));
            for (long retention : new long[]{0, 8192, 8192}) {
                var budget = new PlanningBudget(0, 2_000_000, 2_000_000, retention, 8L << 20, () -> false, System::nanoTime);
                try (var proof = parent(compiler, budget)) {
                    var rows = proof.constraints.stream().map(r ->
                            new ExactLinearProgram.Constraint(Map.copyOf(r.terms()), r.upper())).toList();
                    var keys = List.copyOf(proof.rowKeys);
                    var goals = Map.copyOf(proof.goals);
                    var production = Map.copyOf(proof.productionGoals);
                    var columns = List.copyOf(proof.recipes);
                    long held = budget.reservedBytes();
                    try (var left = arm(compiler, budget, proof, b);
                         var right = arm(compiler, budget, proof, a)) {
                        while (!left.step() | !right.step()) {}
                        check(left, a, 4);
                        check(right, b, 6);
                    }
                    try (var fresh = arm(compiler, budget, null, b)) {
                        while (!fresh.step()) {}
                        check(fresh, a, 4);
                    }
                    for (long spare : new long[]{0, 2048, 6400, 7424, 10_240, 64_000}) {
                        long lock = budget.availableBytes() - spare;
                        if (!budget.tryReserveSpare(lock)) throw new AssertionError();
                        try (var attempt = arm(compiler, budget, proof, a)) {
                            while (!attempt.step()) {}
                            if (attempt.result() != null) check(attempt, b, 6);
                        } finally { budget.release(lock); }
                        if (budget.reservedBytes() != held) throw new AssertionError("Restricted view leaked");
                    }
                    try (var retry = arm(compiler, budget, proof, a)) {
                        while (!retry.step()) {}
                        check(retry, b, 6);
                    }
                    if (!rows.equals(proof.constraints) || !keys.equals(proof.rowKeys) ||
                            !goals.equals(proof.goals) || !production.equals(proof.productionGoals) ||
                            !columns.equals(proof.recipes) || !proof.external.isEmpty() ||
                            !proof.verificationExcluded.isEmpty() || proof.rowTemplates != compiler.rowTemplates ||
                            proof.recoveryTemplates != compiler.recoveryTemplates)
                        throw new AssertionError("Changed the unrestricted domain");
                    try (var pending = arm(compiler, budget, proof, b)) {
                        if (pending.step()) throw new AssertionError("Unexpected instant completion");
                        budget.cancel();
                        try {
                            pending.step();
                            throw new AssertionError("Cancellation ignored");
                        } catch (CancellationException expected) {}
                    }
                    if (budget.reservedBytes() != held) throw new AssertionError("Cancellation leaked");
                }
                if (budget.reservedBytes() != 0) throw new AssertionError("Owner leaked");
            }
            var unique = new GraphCompiler<>(List.of(a));
            var budget = new PlanningBudget(0, 2_000_000, () -> false);
            try (var proof = parent(unique, budget);
                 var declined = arm(unique, budget, proof, a);
                 var ordinary = arm(unique, budget, proof, null)) {
                while (!declined.step()) {}
                if (declined.result() != null) throw new AssertionError("Used an omitted producer");
                while (!ordinary.step()) {}
                check(ordinary, a, 4);
            }
            if (budget.reservedBytes() != 0) throw new AssertionError("Declined view leaked");
        }
        System.out.println("CountDemandTerminalIsolationTest PASS");
    }

    private static GraphRecipe<String> rule(String material, long units) {
        return new GraphRecipe<>("route-" + material, "host-" + material,
                List.of(new GraphRecipe.Slot<>(material, units)), Map.of("T", 2L));
    }

    private static RecipeCountModel<String> parent(GraphCompiler<String> compiler, PlanningBudget budget) {
        return Objects.requireNonNull(RecipeCountModel.forProofs(compiler, "T", 4, STOCK, Map.of(), Set.of(),
                Set.of(), true, budget));
    }

    private static CountDemandSearch<String> arm(GraphCompiler<String> compiler, PlanningBudget budget,
                                                  RecipeCountModel<String> parent, GraphRecipe<String> omit) {
        var search = new CountDemandSearch<>(compiler, "T", 4, STOCK, TERMS, Map.of(), Set.of(),
                true, true, budget, System.nanoTime()).terminalBoundary(Set.of(), 200_000);
        if (omit != null) search.avoidConversion(omit);
        if (parent != null) search.borrow(parent);
        return search;
    }

    private static void check(CountDemandSearch<String> search, GraphRecipe<String> producer, long paid) {
        var plan = Objects.requireNonNull(search.result(), producer.id());
        var raw = producer.inputs().keySet().iterator().next();
        if (!plan.missingExact().equals(Map.of(raw, BigInteger.valueOf(paid))) ||
                plan.recipes().get(producer.id()) != producer ||
                !SequenceSummary.of(plan.steps(), plan.recipes()).delta("T").equals(BigInteger.valueOf(4)))
            throw new AssertionError("Bad binding, purchase or fresh output " + plan.missingExact());
        PlanVerifier.verify(plan.fundedForVerification());
        PlanVerifier.verifyRuntimeInventory(plan.fundedForVerification());
    }
}
