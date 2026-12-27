// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.io.IOException;
import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import static java.math.BigInteger.ONE;
import static java.math.BigInteger.ZERO;

public final class ProofJournalAccountingTest {
    private static final long CAP = 32L << 20;
    private static final int LIMIT = 8192;
    private static final CountProof.Row BOUND = new CountProof.Row(Map.of(0, ONE), ONE);
    private static final CountProof.Row BLOCK = new CountProof.Row(Map.of(0, ONE.negate()), BigInteger.TWO.negate());
    private static final class Rows extends AbstractList<ExactLinearProgram.Constraint> {
        final List<ExactLinearProgram.Constraint> rows;
        int reads;
        Rows(int n, ExactLinearProgram.Constraint row) { rows = Collections.nCopies(n, row); }
        public int size() { return rows.size(); }
        public ExactLinearProgram.Constraint get(int i) { reads++; return rows.get(i); }
    }
    private static final class TrackedOne extends BigInteger {
        int sizes, opposites;
        TrackedOne() { super("1"); }
        @Override public int bitLength() { sizes++; return super.bitLength(); }
        @Override public BigInteger negate() { opposites++; return super.negate(); }
    }
    private static void check(boolean condition, String detail) {
        if (!condition) throw new AssertionError(detail);
    }
    private static PlanningBudget budget(CountProof.Journal j) {
        var b = new PlanningBudget(0, 1_000_000, 1_000_000, 8192, 64L << 20, () -> false, () -> 1L, true);
        b.start();
        b.serviceTicks();
        b.proofJournal(j);
        return b;
    }
    private static CountProof.Certificate valid(String scope) {
        var row = new CountProof.Row(Map.of(0, ONE), ONE.negate());
        var proof = new CountProof.Certificate(scope, 1, List.of(row), List.of(),
                List.of(new CountProof.Fraction(ONE, ONE)), true);
        check(CountProof.verify(proof, 1000) == CountProof.Verdict.VERIFIED, "invalid Farkas control");
        return proof;
    }

    // A journal with one byte can never retain even a header. First establish the refusal,
    // then observe accesses solely from subsequent offers. No injected exceptions or timers.
    private static void visits(String mode) {
        var j = mode.equals("off") ? null : new CountProof.Journal(mode.equals("tiny") ? 1L : CAP);
        if (mode.equals("tiny")) {
            j.add(valid("first"));
            check(j.truncated() && j.entries().isEmpty(), "tiny control");
        }
        var b = budget(j);
        var n = new TrackedOne();
        var terms = new LinkedHashMap<Integer, BigInteger>();
        for (int i = 0; i < 16; i++) terms.put(i, n);
        var rows = new Rows(64, new ExactLinearProgram.Constraint(terms, BigInteger.valueOf(16)));
        var cuts = new Rows(1, new ExactLinearProgram.Constraint(Map.of(0, n), ONE));
        var lo = new BigInteger[16];
        var hi = new BigInteger[16];
        Arrays.fill(lo, ZERO);
        Arrays.fill(hi, ONE);
        n.sizes = n.opposites = 0;
        long start = b.serviceTicks();
        int offers = 8;
        for (int k = 0; k < offers; k++) CountProof.exportCuts(b, "cut", rows, lo, hi, cuts, Set.of());
        int saved = j == null ? 0 : j.entries().size();
        System.out.printf("%s offers=%d rows=%d cuts=%d negations=%d bitLengths=%d retained=%d truncated=%s search=%d compile=%d cache=%d serviceTicks=%d%n",
                mode, offers, rows.reads, cuts.reads, n.opposites, n.sizes, saved, j != null && j.truncated(),
                b.searchWork(), b.compilationWork(), b.cachePreparationWork(), b.serviceTicks() - start);
        check(b.searchWork() == 0 && b.compilationWork() == 0 && b.reservedBytes() == 0, "export entered solver account");
        if (mode.equals("normal")) {
            check(saved > 0 && rows.reads >= 64 && cuts.reads > 0, "positive control was never exported");
            for (var proof : j.entries())
                check(CountProof.verify(proof, 1_000_000) == CountProof.Verdict.VERIFIED, "invalid exported cut");
        } else {
            check(saved == 0 && rows.reads == 0 && cuts.reads == 0 &&
                    n.opposites == 0 && n.sizes == 0, "impossible export traversed the model");
        }
    }

    private static Path file(String name) throws IOException {
        return Files.createTempFile("cgse-journal-" + name, ".bin");
    }

    // Public manual entry creation has an explicit existing contract in ProofArchiveRetentionTest.
    // Preserve that contract separately from the optional solver-originated path.
    private static void manual() throws IOException {
        var j = new CountProof.Journal(CAP);
        var proof = valid("manual");
        for (int i = 0; i < LIMIT; i++) j.add(proof);
        var target = file("manual");
        try {
            j.write(target);
            var old = Files.readAllBytes(target);
            check(CountProof.read(target).entries().equals(j.entries()), "8192 entry round trip");
            j.add(proof);
            check(!j.truncated() && j.entries().size() == LIMIT + 1, "public admission contract changed");
            try {
                j.write(target);
                throw new AssertionError("out-of-format manual write unexpectedly accepted");
            } catch (IOException expected) {
                System.out.printf("manual entries=%d truncated=%s refused=%s oldBytes=%d%n",
                        j.entries().size(), j.truncated(), expected, old.length);
            }
            check(Arrays.equals(old, Files.readAllBytes(target)), "previous 8192-entry file was replaced");
        } finally { Files.deleteIfExists(target); }
    }

    private static void producer() throws IOException {
        var j = new CountProof.Journal(CAP);
        var b = budget(j);
        var lo = new BigInteger[]{ZERO};
        var hi = new BigInteger[]{ONE};
        var cut = new ExactLinearProgram.Constraint(Map.of(0, ONE), ONE);
        for (int i = 0; i <= LIMIT; i++)
            CountProof.exportCuts(b, "cut-" + i, List.of(), lo, hi, List.of(cut), Set.of());
        var saved = j.entries();
        System.out.printf("producer offers=%d retained=%d truncated=%s search=%d compile=%d cache=%d serviceTicks=%d%n",
                LIMIT + 1, saved.size(), j.truncated(), b.searchWork(), b.compilationWork(), b.cachePreparationWork(), b.serviceTicks());
        var target = file("producer");
        try {
            var old = new CountProof.Journal(CAP);
            old.add(valid("old"));
            old.write(target);
            byte[] before = Files.readAllBytes(target);
            try { j.write(target); }
            catch (IOException bad) {
                check(Arrays.equals(before, Files.readAllBytes(target)), "failed solver export replaced old file");
                throw new AssertionError("solver generated an unwritable journal, older file still intact", bad);
            }
            var replay = CountProof.read(target);
            check(!saved.isEmpty() && saved.size() <= LIMIT && replay.entries().equals(saved) &&
                    j.truncated() && replay.truncated(), "solver truncation or replay failure");
            check(b.searchWork() == 0 && b.compilationWork() == 0 && b.reservedBytes() == 0, "journal borrowed solver resources");
            for (var p : replay.entries())
                check(CountProof.verify(p, 1000) == CountProof.Verdict.VERIFIED, "invalid replay");
        } finally { Files.deleteIfExists(target); }
    }

    private static void affine(boolean conflict) {
        var j = new CountProof.Journal(4096);
        var rows = List.of(BOUND);
        String scope = "s".repeat(32768);
        boolean kept;
        long estimate;
        if (conflict) {
            var clause = List.of(BLOCK);
            var source = new CountProof.Certificate(scope, 1, rows, List.of(clause), List.of(), false);
            var p = new CountAffineConflictProof.Certificate(1, rows, source, List.of(), clause, 1, rows, List.of(), clause);
            check(CountAffineConflictProof.verify(p, 10000) == CountProof.Verdict.VERIFIED, "affine clause control");
            estimate = CountAffineConflictProof.bytes(p);
            kept = j.add(p);
        } else {
            var step = new CountProof.Combination(Map.of(0, ONE), ONE, BOUND);
            var source = new CountProof.Derivation(scope, 1, rows, List.of(step));
            var p = new CountAffineProof.Certificate(1, rows, source, List.of(), BOUND, 1, rows, List.of(), BOUND);
            check(CountAffineProof.verify(p, 10000) == CountProof.Verdict.VERIFIED, "affine cut control");
            estimate = CountAffineProof.bytes(p);
            kept = j.add(p);
        }
        System.out.printf("affine conflict=%s scopeChars=%d estimate=%d capacity=4096 kept=%s truncated=%s%n",
                conflict, scope.length(), estimate, kept, j.truncated());
        check(!kept && j.truncated(), "affine archive omitted source scope bytes");
    }

    public static void main(String[] args) {
        var modes = args.length == 0 ? List.of("off","normal","tiny","manual","producer","affine","conflict") : Arrays.asList(args);
        int failures = 0;
        for (var mode : modes) {
            try {
                switch (mode) {
                    case "off", "normal", "tiny" -> visits(mode);
                    case "manual" -> manual();
                    case "producer" -> producer();
                    case "affine", "conflict" -> affine(mode.equals("conflict"));
                    default -> throw new IllegalArgumentException(mode);
                }
                System.out.println("PASS " + mode);
            } catch (IOException | RuntimeException | AssertionError failure) {
                failures++;
                System.err.println("FAIL " + mode);
                failure.printStackTrace();
            }
        }
        check(failures == 0, failures + " failed groups");
    }
}
