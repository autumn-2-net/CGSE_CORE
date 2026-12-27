// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.util.*;

import static java.math.BigInteger.*;
import static org.cgse.core.CapturedProof.*;
import static org.cgse.core.CapturedProof.Claim.*;
import static org.cgse.core.CapturedRecipe.*;
import static org.cgse.core.CountProof.Verdict.*;

/** A forced target can pay its first firing from stock and have net gain below its order. */
public final class CapturedGrossActivationTest {
    private static final int T = 0, A = 1, R = 2, B = 3;
    private static final long WORK = 1_000_000, MEMORY = 16L << 20;
    private static final Map<Integer, Long> STOCK = Map.of(T, 2L, A, 1L, R, 3L);
    private static final Set<Claim> CLAIMS = Set.of(ORIGINAL_INFEASIBLE, REFILL_TYPES, REFILL_PARETO);
    private static final Valuation PRICE = new Valuation(Map.of(R, ONE), ZERO, Map.of(A, valueOf(4)));

    private static Input<Integer> use(int key, long n) {
        return new Input<>(1, List.of(new Candidate<>(new Amount<>(key, n), null, false)));
    }

    private static Pattern rule(String id, int output, long n, List<Input<Integer>> rows) {
        return new Pattern(id, id, rows, List.of(new Amount<>(output, n)), false, true);
    }

    private static void check(boolean condition, Object detail) {
        if (!condition) throw new AssertionError(detail);
    }

    private static void verify(List<Pattern> patterns, boolean valid) {
        var snapshot = new Snapshot(4, patterns, true);
        var request = new Request(T, 3, STOCK, Set.of(), Map.of(), false, true);
        var subject = new Target(snapshot, request, GraphMode.FULL);
        var f = new GraphRecipe<>("F#0", "F", List.of(new GraphRecipe.Slot<>(R, 4, 0)), Map.of(A, 1L));
        var d = new GraphRecipe<>("D#0", "D", List.of(new GraphRecipe.Slot<>(T, 2, 0),
                new GraphRecipe.Slot<>(A, 2, 1)), Map.of(T, 3L));
        var word = new Witness(Map.of(f.id(), f, d.id(), d), List.of(
                new Instruction(Kind.BATCH, f.id(), List.of(), 1),
                new Instruction(Kind.BATCH, d.id(), List.of(), 1),
                new Instruction(Kind.SEQUENCE, null, List.of(0, 1), 1)),
                Map.of(T, TWO, A, ONE, R, valueOf(4)), Map.of());
        var coverage = new CapturedCatalog.Coverage(1, List.of(
                new CapturedCatalog.DomainCoverage("F", ZERO, ONE, List.of(ZERO), true),
                new CapturedCatalog.DomainCoverage("D", ZERO, ONE, List.of(ZERO), true)), false);
        var e = new Evidence(GraphMode.FULL, word, Map.of(R, ONE), CLAIMS, List.of(PRICE));
        var replay = CapturedProof.verifyAgainst(new Certificate(snapshot, request, coverage, null, e),
                subject, WORK, MEMORY);
        check(replay.anchored() && replay.coverage() == VERIFIED && replay.conditional() == VERIFIED &&
                replay.execution() == INCOMPLETE, replay);
        check(valid ? replay.evidence() == VERIFIED && replay.checked().equals(CLAIMS) :
                replay.evidence() == INVALID && replay.checked().isEmpty(), patterns + " " + replay);
    }

    public static void main(String[] args) {
        var growth = rule("G", A, 4, List.of(use(A, 3)));
        var fill = rule("F", A, 1, List.of(use(R, 4)));
        var delivery = rule("D", T, 3, List.of(use(T, 2), use(A, 2)));
        // D gains one T per three outputs, so a strict positive gain needs
        // all three gross outputs. Before the first G or D at least two A
        // must be available. Three R cannot fill the missing A. One more can.
        verify(List.of(growth, fill, delivery), true);
        verify(List.of(delivery, fill, growth), true);
        // Each omitted pattern supplies a concrete way to fulfill the same
        // order with no new stock. The F,D word remains conditionally physical.
        var after = new Input<>(1, List.of(new Candidate<>(new Amount<>(R, 1), A, false)));
        var returned = rule("canister", B, 1, List.of(after));
        verify(List.of(growth, fill, delivery, returned), false);
        for (boolean reusable : List.of(false, true)) {
            var token = new Input<>(1, List.of(new Candidate<>(new Amount<>(A, 1), null, true, reusable)));
            var alternative = rule("read", T, 3, List.of(use(T, 2), token));
            verify(List.of(growth, fill, delivery, alternative), false);
        }
        var free = rule("free", T, 3, List.of(use(T, 2)));
        verify(List.of(free, growth, fill, delivery), false);
    }
}
