// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import static java.math.BigInteger.*;
import static org.cgse.core.ExactLinearProgram.Constraint;
import static org.cgse.core.ExactLinearProgram.Result.*;

/** Admission must fund the cheapest possible proof, including the dual. */
public final class ExactProbeAdmissionTest {
    private static void run(boolean negative, int cap, boolean admitted) {
        int n = 32;
        var rows = new ArrayList<Constraint>();
        for (int i = 0; i < n; i++)
            rows.add(new Constraint(Map.of(i, ONE, (i + 1) % n, ONE), negative && i == 0 ? ONE.negate() : ONE));
        var c = new BigInteger[n];
        Arrays.fill(c, ZERO);
        var b = new PlanningBudget(0, cap, 64L << 20, () -> false, System::nanoTime);
        try (var p = ExactLinearProgram.probe(rows, c, b, null)) {
            if ((p != null) != admitted) throw new AssertionError("probe admission at " + cap);
            if (p == null) {
                if (b.peakBytes() > 0 || b.searchWork() > 8) throw new AssertionError("paid for doomed probe");
                return;
            }
            while (!p.step()) b.checkpoint();
            if (negative) {
                if (p.result() != INFEASIBLE) throw new AssertionError("lost affordable ray");
                var evidence = CountProof.certificate("admission", n, rows, List.of(), p.certificate(), true);
                if (CountProof.verify(evidence, 20_000) != CountProof.Verdict.VERIFIED)
                    throw new AssertionError("invalid ray");
            } else {
                if (p.result() != OPTIMAL) throw new AssertionError("lost affordable optimum");
                for (var x : p.point()) if (x.signum() != 0) throw new AssertionError("wrong point");
            }
        } finally {
            if (b.reservedBytes() != 0) throw new AssertionError("probe ownership leaked");
        }
    }

    public static void main(String[] args) {
        // Admission scans cost 8. The local grant is a quarter of the rest.
        // The zero optimum costs 30 numerical + 64 guesses + 160 row replay.
        run(false, 704, false);
        run(false, 8 + 4 * 254 - 1, false);
        run(false, 8 + 4 * 254, true);
        // A ray does not need primal guesses or optimality residuals.
        run(true, 8 + 4 * 212, true);
        System.out.println("Sparse LP admission accounts for both proof routes");
    }
}
