// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.io.IOException;
import java.math.BigInteger;
import java.nio.file.*;
import java.util.*;

import static java.math.BigInteger.*;
import static org.cgse.core.CountProof.Verdict.*;
import static org.cgse.core.CountRootProof.*;

/** A valid local contradiction has to be about the exact requested model. */
public final class CountRootProofTest {
    private static final long WORK = 100_000;
    private static final Coordinates X = new Coordinates(GraphMode.FULL, List.of(41));
    private static final Coordinates XY = new Coordinates(GraphMode.FULL, List.of(41, 17));

    private static CountProof.Row x(int a, int b) {
        return new CountProof.Row(Map.of(0, valueOf(a)), valueOf(b));
    }

    private static Leaf leaf(Coordinates ids, CountProof.Row... rows) {
        return new Leaf(ids, new CountProof.Certificate("full", ids.columns().size(), List.of(rows),
                List.of(), List.of(), true));
    }

    private static void expect(CountProof.Verdict wanted, CountProof.Verdict actual) {
        if (actual != wanted) throw new AssertionError("Expected " + wanted + ", got " + actual);
    }

    private static void empty() {
        var none = new Coordinates(GraphMode.FULL, List.of());
        var empty = new Target(none, List.of());
        var open = new CountProof.Certificate("full", 0, List.of(), List.of(), List.of(), false);
        expect(VERIFIED, CountProof.verify(open, WORK));
        expect(INVALID, verify(empty, new Leaf(none, open), WORK));
        expect(INVALID, verify(empty, leaf(none), WORK)); // The empty assignment is feasible.
        var impossible = new CountProof.Row(Map.of(), ONE.negate());
        expect(INVALID, verify(empty, leaf(none, impossible), WORK));
        expect(VERIFIED, verify(new Target(none, List.of(impossible)), leaf(none, impossible), WORK));
    }

    private static void weights() {
        var rows = List.of(x(2, 1), x(-2, -1)); // Rational solution x = 1/2.
        var target = new Target(X, rows);
        var one = new CountProof.Fraction(ONE, ONE);
        var zero = new CountProof.Fraction(ZERO, ONE);
        var steps = List.of(new CountProof.Combination(Map.of(0, ONE), TWO, x(1, 0)),
                new CountProof.Combination(Map.of(1, ONE), TWO, x(-1, -1)));
        var raw = new CountProof.Certificate("full", 1, rows, List.of(), List.of(one, one), true);
        expect(INVALID, verify(target, new Leaf(X, raw), WORK));
        var weights = List.of(zero, zero, one, one);
        var open = new CountProof.Certificate("full", 1, rows, List.of(), weights, false, steps);
        expect(VERIFIED, CountProof.verify(open, WORK));
        expect(INVALID, verify(target, new Leaf(X, open), WORK));
        var closed = new CountProof.Certificate("any label", 1, rows, List.of(), weights, true, steps);
        expect(VERIFIED, verify(target, new Leaf(X, closed), WORK));
        expect(INVALID, verify(target, new Leaf(X, new CountProof.Certificate(
                "full", 1, rows, List.of(), weights, true)), WORK));
    }

    private static void merge(Path file) throws IOException {
        // Both local intervals refute x <= 0, but their union misses the witness x = 0.
        var left = leaf(X, x(1, 0), x(1, -1));
        var right = leaf(X, x(1, 0), x(-1, -1));
        expect(VERIFIED, CountProof.verify(left.proof(), WORK));
        expect(VERIFIED, CountProof.verify(right.proof(), WORK));
        var feasible = new Target(X, List.of(x(1, 0)));
        expect(INVALID, verify(feasible, left, WORK));
        expect(INVALID, verify(feasible, new Split(x(1, -1), left, right), WORK));

        // x + y = 1, x = y. Plain bounds propagation stalls until x is split.
        var a = new CountProof.Row(Map.of(0, ONE, 1, ONE), ONE);
        var b = new CountProof.Row(Map.of(0, ONE.negate(), 1, ONE.negate()), ONE.negate());
        var c = new CountProof.Row(Map.of(0, ONE, 1, ONE.negate()), ZERO);
        var d = new CountProof.Row(Map.of(0, ONE.negate(), 1, ONE), ZERO);
        var target = new Target(XY, List.of(a, b, c, d));
        expect(INVALID, verify(target, leaf(XY, a, b, c, d), WORK));
        left = leaf(XY, a, b, c, d, x(1, 0));
        right = leaf(XY, a, b, c, d, x(-1, -1));
        var complete = new Split(x(1, 0), left, right);
        expect(INVALID, verify(target, new Split(x(1, 0), left, null), WORK));
        expect(INVALID, verify(target, new Split(x(1, 0), left, left), WORK));
        var restricted = new Coordinates(GraphMode.ACYCLIC, XY.columns());
        expect(INVALID, verify(target, new Split(x(1, 0), left, new Leaf(restricted, right.proof())), WORK));
        long[] work = { 0 };
        expect(VERIFIED, verify(target, complete, WORK, units -> work[0] += units));
        expect(INCOMPLETE, verify(target, complete, 0));
        expect(INCOMPLETE, verify(target, complete, work[0] - 1));
        expect(VERIFIED, verify(target, complete, work[0]));
        write(file, complete);
        expect(VERIFIED, verify(target, read(file), WORK));
        Files.write(file, new byte[] { 0 }, StandardOpenOption.APPEND);
        rejectArchive(file);
    }

    private static void rejectArchive(Path file) throws IOException {
        try {
            read(file);
            throw new AssertionError("Unexpected root archive");
        } catch (IOException expected) {}
    }

    private static void live(Path file) throws IOException {
        // The second column is deliberately unused. It still belongs to the target.
        var expected = new Target(XY, List.of(x(1, 0), x(-1, -1)));
        var rows = List.of(new ExactLinearProgram.Constraint(Map.of(0, ONE), ZERO),
                new ExactLinearProgram.Constraint(Map.of(0, ONE.negate()), ONE.negate()));
        var journal = new CountProof.Journal(1L << 20);
        var budget = new PlanningBudget(0, 1_000_000, 16L << 20, () -> false, System::nanoTime);
        budget.proofJournal(journal);
        try (var lp = new ExactLinearProgram(2, rows, new BigInteger[] { ZERO, ZERO }, budget)) {
            while (!lp.step()) {}
            if (lp.result() != ExactLinearProgram.Result.INFEASIBLE) throw new AssertionError(lp.result());
        }
        if (budget.reservedBytes() != 0 || journal.truncated() || journal.entries().size() != 1)
            throw new AssertionError(budget.diagnostics());
        var local = journal.entries().get(0);
        if (local.farkas().isEmpty()) throw new AssertionError("Expected an exact LP certificate");
        var evidence = new Leaf(XY, local);
        expect(VERIFIED, verify(expected, evidence, WORK));
        expect(INVALID, verify(new Target(XY, List.of(x(-1, -1), x(1, 0))), evidence, WORK));
        expect(INVALID, verify(new Target(XY, List.of(x(1, 1), x(-1, -1))), evidence, WORK));
        expect(INVALID, verify(new Target(X, expected.axioms()), evidence, WORK));
        var swapped = new Coordinates(GraphMode.FULL, List.of(17, 41));
        expect(INVALID, verify(new Target(swapped, expected.axioms()), evidence, WORK));
        var repeated = new Coordinates(GraphMode.FULL, List.of(41, 41));
        expect(INVALID, verify(new Target(repeated, expected.axioms()), new Leaf(repeated, local), WORK));
        journal.write(file);
        rejectArchive(file);
        expect(VERIFIED, CountProof.verify(CountProof.read(file).entries().get(0), WORK));
        write(file, evidence);
        expect(VERIFIED, verify(expected, read(file), WORK));
    }

    public static void main(String[] args) throws Exception {
        empty();
        weights();
        var file = Files.createTempFile("cgse-count-root-", ".bin");
        try {
            live(file);
            merge(file);
        } finally {
            Files.deleteIfExists(file);
        }
    }
}
