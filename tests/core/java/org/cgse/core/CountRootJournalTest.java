// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.io.IOException;
import java.math.BigInteger;
import java.nio.file.*;
import java.util.*;

import static java.math.BigInteger.*;
import static org.cgse.core.CountProof.Verdict.*;

public final class CountRootJournalTest {
    private static final long WORK = 100_000;
    private static final CountRootProof.Coordinates FULL = new CountRootProof.Coordinates(GraphMode.FULL, List.of(31));
    private static final CountRootProof.Coordinates OTHER = new CountRootProof.Coordinates(GraphMode.ACYCLIC, List.of(31));

    private static CountProof.Row row(int sign, int bound) {
        return new CountProof.Row(Map.of(0, valueOf(sign)), valueOf(bound));
    }

    private static CountRootProof.Target target(boolean signed) {
        // Original rows followed by the two explicit domain bounds.
        return new CountRootProof.Target(FULL, List.of(row(1, 0), row(-1, -1),
                row(-1, signed ? 1 : 0), row(1, signed ? 0 : 1)));
    }

    private static void expect(CountProof.Verdict wanted, CountProof.Verdict actual) {
        if (actual != wanted) throw new AssertionError("Expected " + wanted + ", got " + actual);
    }

    private static CountProof.Certificate solve(CountProof.Journal before, CountProof.Journal after,
                                                CountRootProof.Coordinates source, boolean signed) {
        var rows = List.of(new ExactLinearProgram.Constraint(Map.of(0, ONE), ZERO),
                new ExactLinearProgram.Constraint(Map.of(0, ONE.negate()), ONE.negate()));
        var budget = new PlanningBudget(0, 1_000_000, 4L << 20, () -> false, System::nanoTime);
        budget.proofJournal(before);
        var low = new BigInteger[] { signed ? ONE.negate() : ZERO };
        var high = new BigInteger[] { signed ? ZERO : ONE };
        int index = after.entries().size();
        try (var search = new CountCdcl(rows, low, high, budget, 32768, CountCdcl.Branching.ACTIVITY,
                source == null ? null : new CountProof.Source(before, source))) {
            if (search.step()) throw new AssertionError("Expected another row");
            budget.proofJournal(after);
            while (!search.step()) {}
            if (!search.infeasible()) throw new AssertionError(budget.diagnostics());
        }
        if (budget.reservedBytes() != 0 || after.entries().size() != index + 1)
            throw new AssertionError(budget.diagnostics());
        var proof = after.entries().get(index);
        if (!proof.closed()) throw new AssertionError(proof);
        expect(VERIFIED, CountProof.verify(proof, WORK));
        return proof;
    }

    private static void localOnly(Path file) throws IOException {
        var local = new CountProof.Journal(1L << 20);
        solve(local, local, null, false);
        expect(INCOMPLETE, CountProof.verify(target(false), local, WORK));
        solve(local, local, FULL, true);
        expect(INCOMPLETE, CountProof.verify(target(true), local, WORK));
        var switched = new CountProof.Journal(1L << 20);
        solve(local, switched, FULL, false);
        expect(INCOMPLETE, CountProof.verify(target(false), switched, WORK));
        try {
            switched.writeRoot(file);
            throw new AssertionError("Unverified root published");
        } catch (IOException expected) {}
    }

    private static void retain(Path file) throws IOException {
        var journal = new CountProof.Journal(16_384);
        var expected = target(false);
        var restricted = solve(journal, journal, OTHER, false);
        expect(INVALID, CountProof.verify(expected, journal, WORK));
        var first = solve(journal, journal, FULL, false);
        var differentIds = new CountRootProof.Coordinates(GraphMode.FULL, List.of(32));
        expect(INVALID, CountProof.verify(new CountRootProof.Target(differentIds, expected.axioms()), journal, WORK));
        expect(INVALID, CountProof.verify(new CountRootProof.Target(FULL, expected.axioms().subList(0, 2)), journal, WORK));

        long[] used = { 0 };
        expect(INVALID, CountRootProof.verify(expected, new CountRootProof.Leaf(OTHER, restricted), WORK, n -> used[0] += n));
        expect(VERIFIED, CountRootProof.verify(expected, new CountRootProof.Leaf(FULL, first), WORK, n -> used[0] += n));
        expect(INCOMPLETE, CountProof.verify(expected, journal, used[0] - 1));
        if (journal.root() != null) throw new AssertionError("Partial replay committed");
        expect(VERIFIED, CountProof.verify(expected, journal, used[0]));
        var established = journal.root();
        if (established == null || established.proof() != first) throw new AssertionError("Wrong entry retained");

        journal.write(file);
        var local = CountProof.read(file);
        if (!local.entries().equals(journal.entries()) || local.truncated()) throw new AssertionError("CGP round trip");
        expect(INCOMPLETE, CountProof.verify(expected, local, WORK));

        solve(journal, journal, FULL, false);
        journal.add(new CountProof.Certificate("x".repeat(16_384), 0, List.of(), List.of(), List.of(), false));
        if (!journal.truncated()) throw new AssertionError("Expected bounded archive failure");
        expect(INCOMPLETE, CountProof.verify(expected, journal, 1));
        var other = new CountRootProof.Target(OTHER, expected.axioms());
        // The restricted proof preceded the funded full root. Both are
        // independently addressable, even when later exports were truncated.
        var second = CountProof.replay(other, journal, WORK);
        expect(VERIFIED, second.verdict());
        if (second.evidence().proof() != restricted) throw new AssertionError("Scope confusion");
        CountRootProof.write(file, second.evidence());
        expect(VERIFIED, CountProof.read(file, other, WORK));
        expect(INVALID, CountProof.read(file, expected, WORK));
        expect(INVALID, CountProof.verify(new CountRootProof.Target(differentIds, expected.axioms()), journal, WORK));
        if (journal.root() != established) throw new AssertionError("Established proof was displaced");
        journal.writeRoot(file);
        expect(INCOMPLETE, CountProof.read(file, expected, 1));
        expect(VERIFIED, CountProof.read(file, expected, WORK));
        expect(INVALID, CountProof.read(file, new CountRootProof.Target(OTHER, expected.axioms()), WORK));
    }

    public static void main(String[] args) throws Exception {
        var file = Files.createTempFile("cgse-count-root-journal-", ".bin");
        try {
            localOnly(file);
            retain(file);
        } finally {
            Files.deleteIfExists(file);
        }
    }
}
