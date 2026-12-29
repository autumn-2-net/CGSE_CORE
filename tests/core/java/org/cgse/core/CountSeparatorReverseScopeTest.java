// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;
import java.math.BigInteger;
import java.util.List;
import java.util.Map;
public final class CountSeparatorReverseScopeTest {
    public static void main(String[] args) {
        for (String mode : args.length==0 ? new String[]{"control","nomemo","empty","last","both"} : args) run(mode);
    }
    static void run(String mode) {
        var one = BigInteger.ONE;
        var rows = List.of(new ExactLinearProgram.Constraint(Map.of(0, BigInteger.TWO), one),
                           new ExactLinearProgram.Constraint(Map.of(0, BigInteger.TWO.negate()), one.negate()));
        // Locate the final physical decision from an unconstrained run
        // rather than assuming a fixed number of preprocessing steps.
        int visits = 0;
        var base = new PlanningBudget(0, 1_000_000, 1L<<20, () -> false, System::nanoTime);
        try (var control = new CountSeparator(rows, new BigInteger[]{BigInteger.ZERO}, new BigInteger[]{one}, base)) {
            while (!control.step()) visits++;
            if (!control.infeasible()) throw new AssertionError("Expected 2x = 1 to fail");
        }
        if (base.reservedBytes() != 0) throw new AssertionError("control leak");
        var b = new PlanningBudget(0, 1_000_000, 1L<<20, () -> false, System::nanoTime);
        if (!mode.equals("nomemo")) b.proofJournal(new CountProof.Journal(1L<<20));
        try (var s = new CountSeparator(rows, new BigInteger[]{BigInteger.ZERO}, new BigInteger[]{one}, b)) {
            for (int i=0; i<visits; i++) if (s.step()) throw new AssertionError("fixture " + i + " " + b.diagnostics());
            long free = switch(mode) { case "control" -> b.availableBytes(); case "empty" -> 1024;
                case "last" -> 512; case "both","nomemo" -> 0; default -> throw new IllegalArgumentException(mode); };
            long holding = b.availableBytes() - free;
            if (holding < 0 || !b.tryReserve(holding)) throw new AssertionError("fixture memory");
            try {
                if (!s.step() || !s.infeasible() || s.counts()!=null) throw new AssertionError("lost 2x=1 contradiction " + mode + " " + b.diagnostics());
            } finally { b.release(holding); }
            if (b.proofJournal()!=null && !b.proofJournal().truncated()) {
                var proof = b.proofJournal().entries().get(0);
                if (!proof.closed() || CountProof.verify(proof, 100000)!=CountProof.Verdict.VERIFIED)
                    throw new AssertionError("bad proof " + proof);
            }
        }
        if (b.reservedBytes()!=0) throw new AssertionError("leak "+b.reservedBytes());
    }
}
