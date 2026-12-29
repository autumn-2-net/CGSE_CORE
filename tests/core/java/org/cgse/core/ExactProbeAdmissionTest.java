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
    private static long run(boolean negative, long cap) {
        int n = 32;
        var rows = new ArrayList<Constraint>();
        for (int i = 0; i < n; i++)
            rows.add(new Constraint(Map.of(i, ONE, (i + 1) % n, ONE), negative && i == 0 ? ONE.negate() : ONE));
        var c = new BigInteger[n];
        Arrays.fill(c, ZERO);
        var b = new PlanningBudget(0, cap, 64L << 20, () -> false, System::nanoTime);
        try (var p = ExactLinearProgram.probe(rows, c, b, null)) {
            if (p == null) throw new AssertionError("Sparse probe unavailable");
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
            return b.searchWork();
        } finally {
            if (b.reservedBytes() != 0) throw new AssertionError("probe ownership leaked");
        }
    }

    public static void main(String[] args) {
        for (var negative : new boolean[]{false, true}) {
            long paid = run(negative, 100_000);
            if (run(negative, paid) != paid) throw new AssertionError("Lost exact terminal claim");
            try {
                run(negative, paid - 1);
                throw new AssertionError("Published a conclusion without completing replay");
            } catch (PlanningBudget.Exhausted stop) {
                if (stop.limit() != PlanningBudget.Limit.SEARCH_LIMIT) throw stop;
            }
        }
    }
}
