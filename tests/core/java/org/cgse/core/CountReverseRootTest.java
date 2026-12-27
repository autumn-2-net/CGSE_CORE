// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.List;
import java.util.Map;

/** A conflict with no decision cannot depend on optional strengthening of its reasons. */
public final class CountReverseRootTest {
    private static final BigInteger Z = BigInteger.ZERO, O = BigInteger.ONE, T = BigInteger.TWO;
    public static void main(String[] args) {
        for (var m : args.length > 0 ? args : new String[]{"control","memory","work","lcg"}) run(m);
    }
    static void run(String m) {
        boolean lcg = m.equals("lcg");
        // Both inequalities are weighted after Boolean compilation, neither is
        // a clause. At level 0 the first forces x=0. The second then conflicts.
        var rows = lcg ? List.of(new ExactLinearProgram.Constraint(Map.of(0, O), O.negate())) :
            List.of(new ExactLinearProgram.Constraint(Map.of(0, T, 1, O), O),
                    new ExactLinearProgram.Constraint(Map.of(0, T.negate(), 1, O.negate()), T.negate()));
        var low = lcg ? new BigInteger[]{Z} : new BigInteger[]{Z, Z};
        var high = lcg ? new BigInteger[]{O} : new BigInteger[]{O, O};
        var b = new PlanningBudget(0, 1_000_000, 1L << 20, () -> false, System::nanoTime);
        b.proofJournal(new CountProof.Journal(1L << 20));
        try (var i = lcg ? new CountLcg(rows, low, high, b, 32768) : null;
             var p = lcg ? null : new CountCdcl(rows, low, high, b, 32768)) {
            if (!lcg) {
                // compile 2 rows, propagate first, consume watch, propagate second.
                for (int n = 1; n <= 5; n++) {
                    if (p.step() && n < 5) throw new AssertionError("changed step " + n + " " + b.diagnostics());
                }
            } else i.step();
            if (!(lcg ? i.infeasible() : p.infeasible()))
                throw new AssertionError("Unpublished root conflict");
            long holding = m.equals("memory") || lcg ? b.availableBytes() : 0;
            if (!b.tryReserve(holding)) throw new AssertionError("pressure setup");
            try {
                if (m.equals("work")) b.charge(b.remainingWork()-1);
                boolean done = lcg ? i.step() : p.step();
                if (!done || !(lcg ? i.infeasible() : p.infeasible()))
                    throw new AssertionError(m + " root terminal result lost " + b.diagnostics());
            } finally { b.release(holding); }
            var entries = b.proofJournal().entries();
            if (entries.size() != 1 || !entries.get(0).closed() ||
                CountProof.verify(entries.get(0), 100_000) != CountProof.Verdict.VERIFIED)
                throw new AssertionError("unverified root journal " + entries);
        }
        if (b.reservedBytes()!=0) throw new AssertionError("leak " + b.reservedBytes());
    }
}
