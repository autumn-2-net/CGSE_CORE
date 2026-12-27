// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.List;
import java.util.Map;

/** The terminal empty nogood is optional. Missing workspace for analysis is not. */
public final class CountRootMemoryTest {
    public static void main(String[] args) {
        for (String mode : args.length == 0 ?
                new String[]{"lcg", "pb", "lcgJournal", "pbJournal", "control", "refuse"} : args) {
            if (mode.equals("control") || mode.equals("refuse")) {
                run(mode, true);
                run(mode, false);
            } else run(mode, mode.startsWith("lcg"));
        }
    }

    private static void run(String mode, boolean lcg) {
        // x in [0, 1], x <= -1. No branch or extra assumption is required.
        var rows = List.of(new ExactLinearProgram.Constraint(Map.of(0, BigInteger.ONE), BigInteger.ONE.negate()));
        var low = new BigInteger[]{BigInteger.ZERO};
        var high = new BigInteger[]{BigInteger.ONE};
        boolean journal = mode.endsWith("Journal") || mode.equals("control");
        boolean refused = mode.equals("refuse");
        var budget = new PlanningBudget(0, 1_000_000, refused ? 1 : 1L << 20, () -> false, System::nanoTime);
        if (journal) budget.proofJournal(new CountProof.Journal(1L << 20));
        try (var integer = lcg ? new CountLcg(rows, low, high, budget, 32768) : null;
             var bool = lcg ? null : new CountCdcl(rows, low, high, budget, 32768)) {
            // LCG needs this scratch area to derive its conflict. CDCL has
            // already covered the equivalent space with its admitted arrays.
            long analysis = lcg ? 256L + 384L * low.length : 0;
            long held = refused || mode.equals("control") ? 0 : budget.availableBytes() - analysis;
            if (held < 0 || !budget.tryReserve(held)) throw new AssertionError("Pressure fixture failed");
            try {
                while (!(lcg ? integer.step() : bool.step())) {}
                boolean closed = lcg ? integer.infeasible() : bool.infeasible();
                if (closed == refused || (lcg ? integer.counts() : bool.counts()) != null)
                    throw new AssertionError(mode + " lcg=" + lcg + " " + budget.diagnostics());
            } finally { budget.release(held); }
            if (journal) {
                var proofs = budget.proofJournal().entries();
                if (proofs.size() != 1 || !proofs.get(0).closed() ||
                        CountProof.verify(proofs.get(0), 100000) != CountProof.Verdict.VERIFIED)
                    throw new AssertionError("Lost or unverifiable journal " + proofs);
            }
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("Leaked reservation " + budget.reservedBytes());
    }
}
