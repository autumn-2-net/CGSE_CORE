// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import static java.math.BigInteger.ONE;
import static org.cgse.core.CountProof.Verdict.*;

public final class CountArchiveFlagsTest {
    private static final CountProof.Row IMPOSSIBLE = new CountProof.Row(Map.of(), ONE.negate());
    private static final CountRootProof.Coordinates EMPTY = new CountRootProof.Coordinates(GraphMode.FULL, List.of());

    private static void closed(Path file) throws IOException {
        var target = new CountRootProof.Target(EMPTY, List.of(IMPOSSIBLE));
        var local = new CountProof.Certificate("open", 0, target.axioms(), List.of(), List.of(), false);
        CountRootProof.write(file, new CountRootProof.Leaf(EMPTY, local));
        if (CountProof.read(file, target, 100) != INVALID) throw new AssertionError("Open leaf accepted");
        byte[] payload = Files.readAllBytes(file);
        // The last four bytes are the zero number of derived rows.
        int flag = payload.length - 5;
        if (payload[flag] != 0) throw new AssertionError("Incorrect fixture offset");
        payload[flag] = 1;
        Files.write(file, payload);
        if (CountProof.read(file, target, 100) != VERIFIED) throw new AssertionError("Closed control failed");
        payload[flag] = 2;
        Files.write(file, payload);
        try {
            if (CountProof.read(file, target, 100) == VERIFIED)
                throw new AssertionError("Malformed CGR1 closure flag admitted as a root");
        } catch (IOException rejected) {}
    }

    private static void legacy(Path file) throws IOException {
        for (int denominator : List.of(1, 0)) {
            try (var out = new DataOutputStream(Files.newOutputStream(file))) {
                out.writeInt(0x43475032); // CGP2
                out.writeBoolean(false);
                out.writeInt(1);
                out.writeUTF("rational");
                out.writeInt(0);
                CountProof.rows(out, List.of(IMPOSSIBLE));
                out.writeInt(0);
                out.writeInt(1);
                out.writeInt(1); out.writeByte(1);
                out.writeInt(1); out.writeByte(denominator);
                out.writeBoolean(true);
                out.writeInt(0); // Execution entries
            }
            try {
                var journal = CountProof.read(file);
                if (denominator == 0 || CountProof.verify(journal.entries().get(0), 100) != VERIFIED)
                    throw new AssertionError("Unexpected CGP2 replay");
            } catch (IOException rejected) {
                if (denominator != 0) throw rejected;
            }
        }
    }

    public static void main(String[] args) throws Exception {
        var file = Files.createTempFile("cgse-count-archive-flags-", ".bin");
        try {
            if (args.length == 0 || args[0].equals("closed")) closed(file);
            if (args.length == 0 || args[0].equals("legacy")) legacy(file);
        } finally {
            Files.deleteIfExists(file);
        }
    }
}
