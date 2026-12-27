// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.util.*;
import static java.math.BigInteger.*;

/** Added per-round work for scanning already established constant exclusions. */
public final class CountEmptyPremiseTest {
    private static long replay(int limit, int excluded) {
        var ids = new CountRootProof.Coordinates(GraphMode.FULL, List.of(0, 1));
        var rows = List.of(new CountProof.Row(Map.of(0, ONE), valueOf(limit)),
                new CountProof.Row(Map.of(0, ONE.negate(), 1, ONE), ONE.negate()),
                new CountProof.Row(Map.of(0, ONE, 1, ONE.negate()), ZERO));
        // x <= limit, x >= y+1, y >= x. The propagation loop progressively tightens x and y.
        var alwaysFalse = new CountProof.Row(Map.of(), ONE.negate());
        var clauses = Collections.nCopies(excluded, List.of(alwaysFalse));
        var proof = new CountProof.Certificate("bounded", 2, rows, clauses, List.of(), true);
        long[] used = { 0 };
        var verdict = CountRootProof.verify(new CountRootProof.Target(ids, rows),
                new CountRootProof.Leaf(ids, proof), 100_000, n -> used[0] += n);
        if (verdict != CountProof.Verdict.VERIFIED) throw new AssertionError(verdict);
        return used[0];
    }

    public static void main(String[] args) {
        long shortScan = replay(4, 32) - replay(4, 0);
        long longScan = replay(128, 32) - replay(128, 0);
        if (longScan <= shortScan)
            throw new AssertionError("Repeated empty-row checks were free " + shortScan + " vs " + longScan);
    }
}
