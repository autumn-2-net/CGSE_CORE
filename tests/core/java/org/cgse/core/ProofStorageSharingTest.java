// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.file.Files;
import java.util.*;

import static java.math.BigInteger.*;
import static org.cgse.core.CountProof.Verdict.*;

/** Logical occurrences, object identity, expanded replay limits and preservation of checked roots. */
public final class ProofStorageSharingTest {
    private static final int ROWS = 128;
    private static final long WORK = 60_000_000;
    private static final ExactLinearProgram.Constraint INPUT =
            new ExactLinearProgram.Constraint(Map.of(0, ONE), valueOf(-1));

    private static void expect(boolean ok, String detail) {
        if (!ok) throw new AssertionError(detail);
    }

    private static PlanningBudget budget(CountProof.Journal journal) {
        var b = new PlanningBudget(0, WORK, () -> false);
        b.proofJournal(journal);
        return b;
    }

    private static CountProof.Certificate make() {
        var axioms = new ArrayList<CountProof.Row>();
        var weights = new ArrayList<CountProof.Fraction>();
        for (int i = 0; i < ROWS; i++) {
            axioms.add(CountProof.row(INPUT));
            weights.add(new CountProof.Fraction(ONE, ONE));
        }
        return new CountProof.Certificate("proof", 1, axioms, List.of(), weights, true);
    }

    private static void repeated(boolean automatic, boolean alias) throws IOException {
        var journal = new CountProof.Journal(256L << 10);
        var b = budget(journal);
        var first = make();
        for (int i = 0; i < 32; i++) {
            var proof = alias ? first : make();
            if (automatic) b.exportProof(sink -> sink.add(proof));
            else journal.add(proof);
        }
        var entries = journal.entries();
        if (alias) expect(entries.size() == 32 && !journal.truncated(), "lost shared entries");
        else expect(entries.size() < 32 && journal.truncated(), "equal but unshared entries received alias credit");
        expect(!entries.isEmpty() && b.nodes() == 0 && b.reservedBytes() == 0, "export changed solver accounts");
        var file = Files.createTempFile("count-storage-", ".cgp");
        try {
            journal.write(file);
            var loaded = CountProof.read(file);
            expect(loaded.entries().equals(entries) && loaded.truncated() == journal.truncated(), "wire mismatch");
            for (var proof : loaded.entries()) expect(CountProof.verify(proof, WORK) == VERIFIED, "invalid replay");
        } finally { Files.deleteIfExists(file); }
    }

    private static void checkedRoot() throws IOException {
        var journal = new CountProof.Journal(65536);
        var b = budget(journal);
        var coordinates = new CountRootProof.Coordinates(GraphMode.FULL, List.of(31));
        var target = new CountRootProof.Target(coordinates, Collections.nCopies(ROWS, CountProof.row(INPUT)));
        var weights = new ExactRational[ROWS];
        Arrays.fill(weights, ExactRational.ONE);
        b.exportProof(s -> s.addCertificate("bound", 1, Collections.nCopies(ROWS, INPUT), List.of(),
                weights, true, List.of(), new CountProof.Source(journal, coordinates)));
        expect(!journal.truncated() && CountProof.verify(target, journal, WORK) == VERIFIED, "missing root");
        var saved = journal.root();
        var wide = new CountProof.Row(Map.of(0, ONE), ONE.shiftLeft(480000).negate());
        // Sharing a large constant cannot make sixteen wire occurrences fit.
        b.exportProof(s -> s.add(new CountProof.Certificate("wide", 1, Collections.nCopies(16, wide),
                List.of(), List.of(), true)));
        expect(journal.truncated() && journal.entries().size() == 1 && journal.root() == saved,
                "new refusal displaced committed evidence");
        var file = Files.createTempFile("count-checked-", ".cgr");
        try {
            journal.writeRoot(file);
            expect(CountProof.read(file, target, WORK) == VERIFIED, "root failed independent replay");
            expect(CountProof.read(file, target, Files.size(file) - 1) == INCOMPLETE, "decode accounting bypass");
            var other = new CountRootProof.Coordinates(GraphMode.ACYCLIC, List.of(31));
            expect(CountProof.read(file, new CountRootProof.Target(other, target.axioms()), WORK) == INVALID,
                    "different model accepted");
        } finally { Files.deleteIfExists(file); }
    }

    private static void decoder() throws IOException {
        byte[] row = {0,0,0,1, 0,0,0,1, 0,0,0,0, 0,0,0,1,1, 0,0,0,1,-1};
        for (int room : new int[]{519, 520}) {
            try (var in = new CountProof.Decoder(new ByteArrayInputStream(row), WORK, room)) {
                var result = CountProof.rows(in);
                expect(room == 520 && result.equals(List.of(CountProof.row(INPUT))), "wrong decoder accounting");
            } catch (IOException refusal) {
                if (room != 519) throw refusal;
            }
        }
    }

    public static void main(String[] args) throws Exception {
        for (boolean automatic : new boolean[]{true, false})
            for (boolean alias : new boolean[]{true, false}) repeated(automatic, alias);
        checkedRoot();
        decoder();
        System.out.println("Shared rows, replay limits and checked root retention passed");
    }
}
