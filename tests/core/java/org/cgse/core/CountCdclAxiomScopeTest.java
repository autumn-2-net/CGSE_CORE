// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Check the replayed theorem has *exactly* the admitted axioms, never an unlinked resolvent. */
public final class CountCdclAxiomScopeTest {
    private static BigInteger n(long v) { return BigInteger.valueOf(v); }
    private static ExactLinearProgram.Constraint row(int a, int x, int y, int k) {
        return new ExactLinearProgram.Constraint(Map.of(0,n(a), 1,n(x), 2,n(y)), n(k));
    }
    public static void main(String[] args) {
        // For either value of a, one pair demands 2x+y <= 1 and 2x+y >= 2.
        var rows = List.of(row(3,2,1,4), row(3,-2,-1,1), row(-3,2,1,1), row(-3,-2,-1,-2));
        var low = new BigInteger[]{n(0), n(0), n(0)};
        var high = new BigInteger[]{n(1), n(1), n(1)};
        var b = new PlanningBudget(0, 1_000_000, 1L << 20, () -> false, System::nanoTime);
        b.proofJournal(new CountProof.Journal(1L << 20));
        try (var p = new CountCdcl(rows, low, high, b, 32768)) {
            p.preferPhases(1);
            while (!p.step()) {}
            if (!p.infeasible() || b.proofJournal().truncated()) throw new AssertionError("fixture " + b.diagnostics());
            var proof = b.proofJournal().entries().get(0);
            var axioms = new ArrayList<>(rows.stream().map(CountProof::row).toList());
            for (int i=0; i<3; i++) {
                axioms.add(new CountProof.Row(Map.of(i,n(-1)), n(0)));
                axioms.add(new CountProof.Row(Map.of(i,n(1)), n(1)));
            }
            if (!proof.closed() || CountProof.verify(proof, 100_000) != CountProof.Verdict.VERIFIED)
                throw new AssertionError("failed replay " + proof);
            if (!proof.axioms().equals(axioms) || proof.derived().isEmpty())
                throw new AssertionError("wrong scope axioms=" + proof.axioms() + " derived=" + proof.derived() +
                    " detached derivations=" + b.proofJournal().derivations());
        }
        if (b.reservedBytes()!=0) throw new AssertionError("leaked memory");
    }
}
