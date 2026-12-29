// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.io.*;
import java.math.BigInteger;
import java.util.*;

import static java.math.BigInteger.*;
import static org.cgse.core.CountProof.Verdict.*;

/** Both sides of a transferred cut must justify every positive premise. */
public final class CountAffineTransferTest {
    private static void check(boolean ok, String why) {
        if (!ok) throw new AssertionError(why);
    }

    private static CountProof.Row x(int i, long a, long b) {
        return new CountProof.Row(Map.of(i, valueOf(a)), valueOf(b));
    }

    private static final CountProof.Row A = new CountProof.Row(
            Map.of(0, ONE.negate(), 1, ONE, 2, valueOf(-20)), ZERO);
    private static final CountProof.Row B = new CountProof.Row(Map.of(0, ONE.negate(), 2, TEN), ZERO);
    private static final CountProof.Row C = new CountProof.Row(Map.of(0, valueOf(-3), 1, ONE), ZERO);

    private static CountAffineProof.Certificate transfer(long bound, int missing) {
        // Dividing 2*A <= 1 yields A <= 0 over integers, then A+2*B gives C.
        var twice = new CountProof.Row(Map.of(0, valueOf(-2), 1, TWO, 2, valueOf(-40)), ONE);
        var source = new CountProof.Derivation("paired", 3, List.of(twice, B, x(1, 1, 0)), List.of(
                new CountProof.Combination(Map.of(0, ONE), TWO, A),
                new CountProof.Combination(Map.of(1, TWO, 2, ZERO, 3, ONE), ONE, C)));
        var original = new ArrayList<>(List.of(twice, B, x(0, 1, bound), x(1, 1, bound), x(2, 1, bound)));
        var target = new ArrayList<>(List.of(B, A, x(0, 1, bound), x(1, 1, bound), x(2, 1, bound)));
        if (missing == 1) original.remove(twice); // (0,1,0) then violates C.
        if (missing == 2) target.remove(B);       // (0,1,1) then violates C.
        if (missing == 3) target.set(1, new CountProof.Row(twice.terms(), TWO)); // A <= 1 also allows (0,1,0).
        var identity = List.of(x(0, 1, 0), x(1, 1, 0), x(2, 1, 0));
        return new CountAffineProof.Certificate(3, original, source, List.of(), C, 3, target, identity, C);
    }

    private static <P> void interruption(P proof, CountProof.Replay<P> verify) {
        long[] total = {0}, partial = {0};
        check(verify.verify(proof, 1_000_000, n -> total[0] += n) == VERIFIED, "replay control");
        try {
            verify.verify(proof, 1_000_000, n -> {
                partial[0] += n;
                throw new java.util.concurrent.CancellationException();
            });
            throw new AssertionError("Nested replay did not consult the owner");
        } catch (java.util.concurrent.CancellationException expected) {
            check(partial[0] > 0 && partial[0] < total[0], "Replay charged only after completion");
        }
        check(verify.verify(proof, total[0], n -> {}) == VERIFIED, "Interrupted certificate was mutated");
    }

    public static void main(String[] args) throws IOException {
        for (long upper : new long[]{25, 1_000_000_000L, Long.MAX_VALUE}) {
            var bytes = new ByteArrayOutputStream();
            CountAffineProof.write(new DataOutputStream(bytes), transfer(upper, 0));
            var proof = CountAffineProof.read(new DataInputStream(new ByteArrayInputStream(bytes.toByteArray())));
            long[] cost = {0};
            check(CountAffineProof.verify(proof, 1_000_000, n -> cost[0] += n) == VERIFIED,
                    "Paired cancellation was lost at bound " + upper);
            check(cost[0] > 0 && CountAffineProof.verify(proof, cost[0]) == VERIFIED, "Overcharged transfer");
            check(CountAffineProof.verify(proof, cost[0] - 1) == INCOMPLETE, "Partial proof accepted");
        }
        interruption(transfer(25, 0), CountAffineProof::verify);
        var base = List.of(x(0, 1, 8));
        var blocked = List.of(x(0, -1, -9));
        var clause = CountAffineConflictProof.clause(1, base, blocked);
        interruption(new CountAffineConflictProof.Certificate(1, base, clause, List.of(), blocked,
                1, List.of(x(0, 2, 17)), List.of(), blocked), CountAffineConflictProof::verify);
        for (int changed = 1; changed <= 3; changed++)
            check(CountAffineProof.verify(transfer(25, changed), 1_000_000) == INVALID, "Changed scope " + changed);
    }
}
