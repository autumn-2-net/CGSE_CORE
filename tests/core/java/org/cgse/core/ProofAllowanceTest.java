// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.function.LongFunction;

import static java.math.BigInteger.*;
import static org.cgse.core.CountProof.*;
import static org.cgse.core.CountProof.Verdict.*;

/** Draining an independent allowance never invalidates sound evidence. */
public final class ProofAllowanceTest {
    private static void check(boolean ok, Object why) {
        if (!ok) throw new AssertionError(why);
    }

    private static void frontiers(String kind, LongFunction<Verdict> check) {
        for (long i = 0; i <= 10_000; i++) {
            var status = check.apply(i);
            if (status == VERIFIED) {
                check(i > 0 && check.apply(100_000) == VERIFIED, kind);
                return;
            }
            check(status == INCOMPLETE, kind + "/" + i + ": " + status);
        }
        throw new AssertionError(kind);
    }

    private static Row row(int col, BigInteger a, BigInteger b) {
        return new Row(Map.of(col, a), b);
    }

    public static void main(String[] args) {
        var low = row(0, ONE.negate(), ZERO);
        var high = row(0, ONE, ONE);
        var cap = row(0, TWO, ONE);
        var cut = row(0, ONE, ZERO);
        var rounded = new Rounding("half", 1, List.of(low, cap), List.of(ZERO, ONE), TWO, List.of(ZERO), cut);
        frontiers("round", n -> verify(rounded, n));
        var parity = new Divisibility("odd", 1, List.of(cap, row(0, TWO.negate(), ONE.negate())), List.of(ONE, ZERO));
        frontiers("divisibility", n -> verify(parity, n));
        var cover = new Knapsack("cover", 1, cap, List.of(ZERO), List.of(ONE), cut);
        frontiers("cover", n -> verify(cover, n));
        var derive = new Derivation("cut", 1, List.of(cap), List.of(new Combination(Map.of(0, ONE), TWO, cut)));
        frontiers("elimination", n -> verify(derive, n));
        var mapped = new CountAffineProof.Certificate(1, List.of(cap), derive, List.of(cut), cut, 1, List.of(cap), List.of(cut), cut);
        frontiers("affine", n -> CountAffineProof.verify(mapped, n));

        var excess = row(0, ONE.negate(), ONE.negate());
        var conflict = new Certificate("unsupported", 1, List.of(cut), List.of(List.of(excess)), List.of(), false);
        var transferred = new CountAffineConflictProof.Certificate(1, List.of(cut), conflict, List.of(cut), List.of(excess),
                1, List.of(cut), List.of(cut), List.of(excess));
        frontiers("transfer", n -> CountAffineConflictProof.verify(transferred, n));
        var demand = new Row(Map.of(0, ONE, 1, ONE), ONE);
        var clique = new Clique("cap", 2, List.of(low, high, row(1, ONE.negate(), ZERO), row(1, ONE, ONE), demand),
                List.of(ZERO, ZERO), List.of(ONE, ONE), List.of(1, 3), List.of(4), demand);
        frontiers("clique", n -> verify(clique, n));
        var leader = new Row(Map.of(0, ONE, 1, ONE.negate()), ZERO);
        var orbit = new Symmetry("orbit", 2, List.of(demand), List.of(List.of(1, 0)), List.of(leader));
        frontiers("symmetry", n -> verify(orbit, n));
        var impossible = row(0, ONE, ONE.negate());
        var diagram = new Diagram("closed", 1, List.of(impossible), List.of(ZERO), List.of(ONE), List.of(0),
                List.of(List.of(List.of(ONE.negate())), List.of()));
        frontiers("diagram", n -> verify(diagram, n));

        var closed = new Certificate("root", 1, List.of(impossible), List.of(), List.of(), true);
        frontiers("closed", n -> verify(closed, n));
        // Even a mismatched derivation must not be inspected past the
        // authorized prefix. Encoding both subproblems used to overdraw.
        var problem = new CountInduction.Problem(List.of(ZERO), List.of(ONE),
                List.of(List.of(ONE), List.of(TWO)), List.of(List.of(ONE), List.of(ONE)));
        var induction = new CountInduction.Proof(problem, 3, false, closed, closed);
        for (int grant = 0; grant < 6; grant++) {
            long[] used = {0};
            check(CountInduction.verify(induction, grant, n -> used[0] += n) == INCOMPLETE && used[0] <= grant, grant);
        }
        check(CountInduction.verify(induction, 1000, n -> {}) == INVALID, "scope");

        var input = new CapturedProof.Snapshot(1, List.of(), true);
        var q = new CapturedProof.Request(0, 1, Map.of(), Set.of(), Map.of(), false, true);
        var receipt = new CapturedProof.Certificate(input, q, new CapturedCatalog.Coverage(0, List.of(), false), null);
        var target = new CapturedProof.Target(input, q, GraphMode.FULL);
        check(CapturedProof.verify(receipt, 0, 100).coverage() == INCOMPLETE, "stock work");
        check(CapturedProof.verifyAgainst(receipt, target, 100, 0).coverage() == INCOMPLETE, "stock bytes");

        var mutable = new HashMap<Integer, BigInteger>();
        mutable.put(0, ONE);
        var copied = new Row(mutable, ZERO);
        mutable.put(1, null);
        check(copied.equals(cut) && copied.terms().hashCode() == Map.of(0, ONE).hashCode(), "shape");
        try {
            copied.terms().entrySet().iterator().next().setValue(TWO);
            throw new AssertionError("writable row");
        } catch (UnsupportedOperationException ok) {}
        for (var malformed : List.of(new Row(mutable, ZERO), row(-1, ONE, ZERO), row(1, ONE, ZERO))) {
            var changed = new Derivation("cut", 1, List.of(cap, malformed), derive.steps());
            check(verify(changed, 1000) == INVALID, "invalid extra premise");
        }
        var big = new Derivation("cut", 1, Collections.nCopies(4096, high), List.of());
        check(verify(big, 4095) == INCOMPLETE && verify(big, 4096) == VERIFIED, "premise scans");
    }
}
