// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
// Maintained from MddOracle-9268c5ef6e1b. The untouched source is in probes/java.

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import static java.math.BigInteger.*;
import static org.cgse.core.DomainOracle.*;

public final class MddOracle {
    public static void main(String[] args) {
        var rng = new Random(927818);
        long checked = 0;
        int sat = 0, proofs = 0;
        for (int index = 0; index < 4000; index++) {
            var m = sample(rng, index);
            var b = budget();
            var journal = new CountProof.Journal(32L << 20);
            b.proofJournal(journal);
            try (var search = new CountDecisionDiagram(m.rows(), m.low(), m.high(), b)) {
                while (!search.step()) {}
                m.verify(search.counts(), search.infeasible(), List.of());
            }
            for (var proof : journal.diagrams()) {
                check(CountProof.verify(proof, 20_000_000) == CountProof.Verdict.VERIFIED,
                        "invalid diagram proof at " + index);
                proofs++;
            }
            check(!journal.truncated(), "truncated journal at " + index);
            check(b.reservedBytes() == 0, "model leaked at " + index);
            if (!m.solutions().isEmpty()) sat++;
            checked += m.assignments();
        }
        check(proofs > 0, "no proof replayed");

        var rows = equation();
        int cancelled = cancellations(1023, b -> {
            try (var search = new CountDecisionDiagram(rows, new BigInteger[]{ZERO, ZERO},
                    new BigInteger[]{TEN, TEN}, b)) {
                while (!search.step()) {}
                // 3x + 4y = 13 has one nonnegative solution.
                check(!search.infeasible() && Arrays.equals(search.counts(), new BigInteger[]{valueOf(3), ONE}),
                        "lost (3,1) after cancellation checkpoint");
            }
        });
        System.out.printf("MDD models=4000 points=%d sat=%d unsat=%d proofs=%d cancelled=%d/1023%n",
                checked, sat, 4000 - sat, proofs, cancelled);
    }
}
