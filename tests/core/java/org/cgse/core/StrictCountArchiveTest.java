// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.io.*;
import java.nio.file.*;
import java.util.*;

import static java.math.BigInteger.*;
import static org.cgse.core.CountProof.Verdict.*;

public final class StrictCountArchiveTest {
    private static final CountProof.Row FALSE = new CountProof.Row(Map.of(), ONE.negate());
    private static final CountRootProof.Coordinates EMPTY = new CountRootProof.Coordinates(GraphMode.FULL, List.of());
    private static final CountRootProof.Target TARGET = new CountRootProof.Target(EMPTY, List.of(FALSE));
    private static final String LABEL = "X" + (char) 0 + (char) 0x800 + (char) 0xd800;

    private interface Input { void read() throws IOException; }

    private static void reject(Input action) {
        try {
            action.read();
            throw new AssertionError("Malformed count archive accepted");
        } catch (IOException expected) {}
    }

    private static void expect(CountProof.Verdict wanted, CountProof.Verdict actual) {
        if (actual != wanted) throw new AssertionError("Expected " + wanted + ", got " + actual);
    }

    private static void integer(DataOutputStream out, int value) throws IOException {
        out.writeInt(1);
        out.writeByte(value);
    }

    // Independent wire fixtures. CGPB changes rounding, CGPC appends derivations to each certificate.
    private static byte[] local(char version, int truncated, int denominator, boolean padded, boolean duplicate)
            throws IOException {
        var bytes = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(bytes)) {
            out.writeInt(0x43475000 | version);
            out.writeByte(truncated);
            out.writeInt(1);
            out.writeUTF(LABEL);
            out.writeInt(0); // Variables
            out.writeInt(1); // Axioms
            out.writeInt(0); // Terms
            if (padded) {
                out.writeInt(2);
                out.writeShort(-1);
            } else integer(out, -1);
            out.writeInt(0); // Forbidden
            out.writeInt(1); // Farkas
            integer(out, 1);
            integer(out, denominator);
            out.writeBoolean(true);
            if (version >= 'C') out.writeInt(0);
            out.writeInt(duplicate ? 1 : 0); // Execution certificates
            if (duplicate) {
                out.writeUTF("boundary");
                out.writeInt(ExecutionProof.Kind.FORWARD_BOUNDARY.ordinal());
                out.writeInt(2);
                for (int value : new int[] { 0, 1 }) {
                    out.writeInt(1);
                    integer(out, value);
                }
                for (int value : new int[] { 0, 1, 0 }) {
                    out.writeInt(1);
                    out.writeInt(1);
                    integer(out, value);
                }
                out.writeInt(2);
                out.writeInt(0);
                out.writeInt(0);
            }
            for (char section : "3456789ADE".toCharArray()) if (version >= section) out.writeInt(0);
        }
        return bytes.toByteArray();
    }

    private static void history(Path file) throws IOException {
        for (char version : "23456789ABCDE".toCharArray()) {
            Files.write(file, local(version, 0, 1, false, false));
            var log = CountProof.read(file);
            if (log.truncated() || log.entries().size() != 1 || !LABEL.equals(log.entries().get(0).scope()))
                throw new AssertionError("CGP" + version);
            expect(VERIFIED, CountProof.verify(log.entries().get(0), 100));
            expect(INCOMPLETE, CountProof.verify(TARGET, log, 100));
            reject(() -> CountRootProof.read(file));
        }
        Files.write(file, local('3', 1, 1, false, false));
        if (!CountProof.read(file).truncated()) throw new AssertionError("Lost explicit truncation");
        var rawZero = local('2', 0, 1, false, false);
        rawZero[11] = 0; // First byte of LABEL, following the two-byte length.
        for (var data : List.of(rawZero, local('2', 0, 0, false, false), local('E', 0, -1, false, false),
                local('C', 2, 1, false, false), local('2', 0, 1, true, false), local('E', 0, 1, false, true))) {
            Files.write(file, data);
            reject(() -> CountProof.read(file));
        }
    }

    private static CountRootProof.Leaf leaf(CountProof.Row... rows) {
        return new CountRootProof.Leaf(EMPTY, new CountProof.Certificate("leaf", 0, List.of(rows),
                List.of(), List.of(), true));
    }

    private static void root(Path file) throws IOException {
        var evidence = leaf(FALSE);
        CountRootProof.write(file, evidence);
        var bytes = Files.readAllBytes(file);
        long[] replay = { 0 };
        expect(VERIFIED, CountRootProof.verify(TARGET, evidence, 100, spent -> replay[0] += spent));
        expect(VERIFIED, CountRootProof.verify(TARGET, evidence, replay[0]));
        expect(INCOMPLETE, CountProof.read(file, TARGET, bytes.length - 1L));
        expect(INCOMPLETE, CountProof.read(file, TARGET, bytes.length + replay[0] - 1));
        expect(VERIFIED, CountProof.read(file, TARGET, bytes.length + replay[0]));
        reject(() -> CountProof.read(file));
        int flag = bytes.length - 5; // CGPE derived count is zero.
        if (bytes[flag] != 1) throw new AssertionError("Unexpected wire offset");
        bytes[flag] = 0;
        Files.write(file, bytes);
        expect(INVALID, CountProof.read(file, TARGET, 1000));
        bytes[flag] = 2;
        Files.write(file, bytes);
        reject(() -> CountProof.read(file, TARGET, 1000));
        reject(() -> CountRootProof.read(file));
    }

    private static void limits(Path file) throws IOException {
        var guard = new CountProof.Row(Map.of(), ZERO);
        var split = new CountRootProof.Split(guard, leaf(FALSE, guard), leaf(FALSE, FALSE));
        CountRootProof.write(file, split);
        var bytes = Files.readAllBytes(file);
        expect(VERIFIED, CountProof.read(file, TARGET, 1000));
        // A per-leaf reset would incorrectly admit both children.
        try (var in = new CountProof.Decoder(new ByteArrayInputStream(bytes), bytes.length, 2048)) {
            reject(() -> CountRootProof.decode(in));
        }
        try (var in = new CountProof.Decoder(new ByteArrayInputStream(bytes), bytes.length - 1, 1L << 20)) {
            reject(() -> CountRootProof.decode(in));
        }
        // Only the length is present. Reject on memory admission before reading even one row.
        var declaration = new byte[] { 0, 1, 0, 0 };
        try (var in = new CountProof.Decoder(new ByteArrayInputStream(declaration), 100, 1024)) {
            try {
                CountProof.rows(in);
                throw new AssertionError("Unbounded row count");
            } catch (EOFException late) {
                throw new AssertionError("Row payload touched before admission", late);
            } catch (IOException expected) {}
        }
    }

    public static void main(String[] args) throws Exception {
        var file = Files.createTempFile("cgse-strict-count-", ".bin");
        try {
            history(file);
            root(file);
            limits(file);
        } finally {
            Files.deleteIfExists(file);
        }
    }
}
