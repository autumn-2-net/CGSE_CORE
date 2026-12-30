// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
// Maintained from LcgOracle-cacb7ee9ea90. The untouched source is in probes/java.

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import org.cgse.core.ExactLinearProgram.Constraint;

import static java.math.BigInteger.*;
import static org.cgse.core.DomainOracle.*;

public final class LcgOracle {
    public static void main(String[] args) {
        var rng = new Random(927818);
        long checked = 0;
        int sat = 0, proofs = 0, clauses = 0;
        for (int index = 0; index < 4000; index++) {
            var m = sample(rng, index);
            var b = budget();
            var journal = new CountProof.Journal(32L << 20);
            b.proofJournal(journal);
            try (var search = new CountLcg(m.rows(), m.low(), m.high(), b)) {
                while (!search.step()) {}
                var conflicts = search.learnedConflicts();
                m.verify(search.counts(), search.infeasible(), conflicts);
                clauses += conflicts.size();
            }
            for (var proof : journal.entries()) {
                check(CountProof.verify(proof, 20_000_000) == CountProof.Verdict.VERIFIED,
                        "invalid LCG proof at " + index);
                proofs++;
            }
            check(!journal.truncated(), "truncated journal at " + index);
            check(b.reservedBytes() == 0, "model leaked at " + index);
            if (!m.solutions().isEmpty()) sat++;
            checked += m.assignments();
        }
        check(proofs > 0, "no proof replayed");
        wideUnbounded();

        var rows = equation();
        int cancelled = cancellations(1023, b -> {
            try (var search = new CountLcg(rows, new BigInteger[]{ZERO, ZERO},
                    new BigInteger[]{TEN, TEN}, b)) {
                while (!search.step()) {}
                // 3x + 4y = 13 has one nonnegative solution.
                check(!search.infeasible() && Arrays.equals(search.counts(), new BigInteger[]{valueOf(3), ONE}),
                        "lost (3,1) after cancellation checkpoint");
            }
        });
        System.out.printf("LCG models=4000 points=%d sat=%d unsat=%d proofs=%d clauses=%d cancelled=%d/1023%n",
                checked, sat, 4000 - sat, proofs, clauses, cancelled);
    }

    private static void wideUnbounded() {
        for (int variant = 0; variant < 10; variant++) {
            var q = ONE.shiftLeft(100).add(valueOf(variant));
            var rows = List.of(new Constraint(Map.of(0, valueOf(3), 1, valueOf(-2)), q),
                    new Constraint(Map.of(0, valueOf(-3), 1, valueOf(2)), q.negate()));
            var b = budget();
            try (var search = new CountLcg(rows, new BigInteger[]{q, ZERO}, new BigInteger[]{null, null}, b)) {
                while (!search.step()) {}
                var x = search.counts();
                check(!search.infeasible() && x != null && valid(rows, x)
                                && x[0].compareTo(q) >= 0 && x[1].signum() >= 0,
                        "wide unbounded variant " + variant);
            }
            check(b.reservedBytes() == 0, "wide leak");
        }
    }
}
