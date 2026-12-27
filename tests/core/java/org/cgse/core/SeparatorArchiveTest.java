// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.io.IOException;
import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import static java.math.BigInteger.ZERO;
import static java.math.BigInteger.ONE;

public final class SeparatorArchiveTest {
    private record Stats(long search, long compilation, long peak, long services, int entries, int clauses, boolean truncated) {}

    // In each domain 0..d-1 the unique witness is x = y = z = 0.
    // There are (d*d-1) unsupported first separator tuples and (d-1) second tuples.
    // Each rejected tuple emits d failed assignments plus one projected conflict.
    private static Stats run(int d, long archive, boolean persist) throws IOException {
        var b = new PlanningBudget(0, 2_000_000, 2_000_000, 8192, 64L << 20, () -> false, () -> 1L, true);
        var j = archive == 0 ? null : new CountProof.Journal(archive);
        b.proofJournal(j);
        var lo = new BigInteger[]{ZERO, ZERO, ZERO};
        var max = BigInteger.valueOf(d - 1);
        var hi = new BigInteger[]{max, max, max};
        var row = new ExactLinearProgram.Constraint(Map.of(0, ONE, 1, ONE, 2, ONE), ZERO);
        long start = b.serviceTicks();
        try (var s = new CountSeparator(List.of(row), lo, hi, b)) {
            int steps = 0;
            while (!s.step()) if (++steps > 2048) throw new AssertionError("expected bounded separator");
            if (s.infeasible() || !Arrays.equals(s.counts(), lo)) throw new AssertionError("lost the unique witness");
        } finally { if (b.reservedBytes() != 0) throw new AssertionError("workspace leak"); }
        var entries = j == null ? List.<CountProof.Certificate>of() : j.entries();
        int clauses = entries.stream().mapToInt(p -> p.forbidden().size()).sum();
        var stats = new Stats(b.searchWork(), b.compilationWork(), b.peakBytes(), b.serviceTicks() - start,
                entries.size(), clauses, j != null && j.truncated());
        System.out.println("d=" + d + " archive=" + archive + " expectedRawClauses=" +
                (d * d + d - 2) * (d + 1) + " " + stats);
        if (persist) {
            if (j == null) throw new AssertionError("missing journal");
            var path = Files.createTempFile("cgse-separator", ".bin");
            try {
                j.write(path);
                var replay = CountProof.read(path);
                if (!entries.equals(replay.entries()) || replay.truncated() != j.truncated())
                    throw new AssertionError("archive changed during replay");
                if (d == 4) {
                    if (stats.truncated || stats.entries != 1 || stats.clauses != 90)
                        throw new AssertionError("small separator control");
                    for (var p : entries) if (CountProof.verify(p, 1_000_000) != CountProof.Verdict.VERIFIED)
                        throw new AssertionError("invalid separator control certificate");
                }
            } finally { Files.deleteIfExists(path); }
        }
        return stats;
    }

    public static void main(String[] args) throws IOException {
        var modes = args.length == 0 ? List.of("small", "tiny", "large") : Arrays.asList(args);
        for (var mode : modes) switch (mode) {
            case "small" -> run(4, 64L << 20, true);
            case "tiny" -> {
                var plain = run(20, 0, false);
                var tiny = run(20, 1, false);
                System.out.println("tiny-extra-request-peak=" + (tiny.peak - plain.peak));
                if (!tiny.truncated || tiny.entries != 0 || tiny.search != plain.search ||
                        tiny.compilation != plain.compilation) throw new AssertionError("tiny journal changed result or work");
            }
            case "large" -> run(20, 64L << 20, true);
            default -> throw new IllegalArgumentException(mode);
        }
    }
}
