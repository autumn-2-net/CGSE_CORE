// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;

import static java.math.BigInteger.*;

/** A joint integer contradiction can have mutually consistent coordinate intervals. */
public final class CountOppositionReceiptTest {
    private static CountProof.Row row(long coefficient, long last, long upper) {
        return new CountProof.Row(Map.of(0, valueOf(coefficient), 1, valueOf(coefficient),
                2, valueOf(last)), valueOf(upper));
    }

    private static CountProof.Certificate pair(CountProof.Row first, CountProof.Row second) {
        return new CountProof.Certificate("two_supplied_premises", 3, List.of(first),
                List.of(List.of(second)), List.of(), false);
    }

    public static void main(String[] args) {
        // Over the rationals 4/3 <= x+y+z <= 3/2. Integer rounding
        // proves 2 <= x+y+z <= 1. Both orders of the same receipt work.
        var cap = row(2, 2, 3);
        var need = row(-3, -3, -4);
        for (var proof : List.of(pair(cap, need), pair(need, cap))) {
            var paid = new AtomicLong();
            if (CountProof.verify(proof, 1_000, paid::addAndGet) != CountProof.Verdict.VERIFIED ||
                    paid.get() == 0 || CountProof.verify(proof, paid.get() - 1) != CountProof.Verdict.INCOMPLETE ||
                    CountProof.verify(proof, paid.get()) != CountProof.Verdict.VERIFIED)
                throw new AssertionError("the two supplied integer rows must close at exactly the charged cost");
        }
        // Adding a third loose premise would require discovering an opposing
        // pair. The checker only replays the two supplied premises directly.
        var unmarked = new CountProof.Certificate("unmarked", 3, List.of(cap, row(1, 1, 100)),
                List.of(List.of(need)), List.of(), false);
        if (CountProof.verify(unmarked, 1_000) != CountProof.Verdict.INVALID)
            throw new AssertionError("the checker searched for opposed rows");
        // z=1, or z=2 with the wider cap, satisfies each variant.
        // Matching only the first term,
        // absolute coefficients or an old upper bound would be unsound.
        for (var proof : List.of(pair(cap, row(-3, -6, -4)), pair(cap, row(-3, -3, -3)),
                pair(row(2, 2, 4), need), pair(cap, row(3, -6, -4)))) {
            if (CountProof.verify(proof, 1_000) != CountProof.Verdict.INVALID)
                throw new AssertionError("a feasible point survived a claimed contradiction");
        }
    }
}
