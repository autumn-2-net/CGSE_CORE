// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import static java.math.BigInteger.*;
import static org.cgse.core.CapturedProof.*;
import static org.cgse.core.CapturedProof.Claim.*;
import static org.cgse.core.CapturedRecipe.*;
import static org.cgse.core.CountProof.Verdict.*;

/** A refill cannot hide the starter it purchases by omitting the declared seed. */
public final class CapturedPaddedSeedTest {
    private static final int A = 0, D = 1, T = 2;
    private static final long WORK = 1_000_000, MEMORY = 16L << 20;
    private static final GraphRecipe<Integer> P = new GraphRecipe<>("P#0", "P", List.of(
            new GraphRecipe.Slot<>(A, 1, 0), new GraphRecipe.Slot<>(D, 1, 1)), Map.of(T, 1L));
    private static final GraphRecipe<Integer> G = new GraphRecipe<>("G#0", "G",
            List.of(new GraphRecipe.Slot<>(A, 1, 0)), Map.of(A, 2L));

    private static Input<Integer> input(int key) {
        return new Input<>(1, List.of(new Candidate<>(new Amount<>(key, 1), null, false)));
    }

    private static void check(boolean pass, Object message) {
        if (!pass) throw new AssertionError(message);
    }

    private static Replay replay(Map<Integer, Long> stock, Map<Integer, Long> seeds, BigInteger a,
                                 Map<Integer, BigInteger> bill, Set<Claim> claims) {
        var p = new Pattern("P", "P", List.of(input(A), input(D)), List.of(new Amount<>(T, 1)), false, true);
        var g = new Pattern("G", "G", List.of(input(A)), List.of(new Amount<>(A, 2)), false, true);
        var snapshot = new Snapshot(3, List.of(p, g), true);
        var request = new Request(T, 1, stock, Set.of(), Map.of(), true, true);
        var target = new Target(snapshot, request, GraphMode.FULL);
        var coverage = new CapturedCatalog.Coverage(1, List.of(
                new CapturedCatalog.DomainCoverage("P", ONE, ONE, List.of(), true),
                new CapturedCatalog.DomainCoverage("G", ONE, ONE, List.of(), true)), true);
        var word = new Witness(Map.of(P.id(), P), List.of(new Instruction(Kind.BATCH, P.id(), List.of(), 1)),
                Map.of(A, a, D, ONE), seeds);
        var extra = new Evidence(GraphMode.FULL, bill.isEmpty() ? null : word, bill, claims, List.of());
        var result = CapturedProof.verifyAgainst(new Certificate(snapshot, request, coverage,
                bill.isEmpty() ? word : null, extra), target, WORK, MEMORY);
        check(result.anchored() && result.coverage() == VERIFIED, result);
        return result;
    }

    public static void main(String[] args) {
        // P must run exactly once. Only one D exists. With no growth the
        // minimal debit is one A and P leaves zero. With any growth the net
        // change of A is nonnegative and the first debit is a prefix loan.
        var stock = Map.of(D, 1L);
        var seed = Map.of(A, 1L);
        var program = new PlanStep.Batch(P.id(), 1);
        var recipes = Map.of(P.id(), P);
        var ordinary = PlanVerifier.initialExact(program, recipes, T, 1, Map.of());
        var safe = PlanVerifier.initialExact(program, recipes, T, 1, seed);
        check(ordinary.equals(Map.of(A, ONE, D, ONE)), ordinary);
        check(safe.equals(Map.of(A, TWO, D, ONE)), safe);
        var b = new PlanningBudget(0, WORK, WORK, 8192, MEMORY, () -> false, System::nanoTime, true);
        try (var guard = new SeedStartupGuard<>(List.of(P, G), SequenceSummary.recipe(P), stock,
                Map.of(), Set.of(), T, 1, b)) {
            while (!guard.step()) {}
            check(guard.lost().equals(seed), guard.lost());
        }
        check(b.reservedBytes() == 0, "startup workspace leak");

        var refill = Set.of(ORIGINAL_INFEASIBLE, REFILL_TYPES);
        var paid = replay(stock, seed, TWO, Map.of(A, TWO), refill);
        check(paid.conditional() == VERIFIED && paid.evidence() == VERIFIED && paid.checked().equals(refill), paid);
        var shortByOne = replay(stock, Map.of(), ONE, Map.of(A, ONE), Set.of());
        check(shortByOne.conditional() != VERIFIED, shortByOne);
        // Inventory independently present in the original order is real.
        var existing = replay(Map.of(D, 1L, A, 2L), Map.of(), ONE, Map.of(), Set.of());
        check(existing.execution() == VERIFIED, existing);

        // Remove only the declared seed. The initial amount and supplied bill
        // still include the extra A. No seed optimum follows from that padding.
        var forged = replay(stock, Map.of(), TWO, Map.of(A, TWO),
                Set.of(ORIGINAL_INFEASIBLE, REFILL_TYPES, SEED_TYPES, SEED_PARETO));
        check(forged.evidence() != VERIFIED && !forged.checked().contains(SEED_TYPES) &&
                !forged.checked().contains(SEED_PARETO), "undeclared starter certified " + forged);
    }
}
