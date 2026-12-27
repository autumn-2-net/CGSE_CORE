// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;
import java.math.BigInteger;
import java.util.*;

/** Attach/detach at a public step boundary. The 0-1 domain has x >= 1 and x <= 0.
 * No export is allowed to corrupt or replace that proof. */
public final class CountJournalSwitchTest {
    private static void check(boolean ok, String context) {
        if (!ok) throw new AssertionError(context);
    }

    private static void replay(CountProof.Journal log, String mode) {
        for (var proof : log.entries())
            check(CountProof.verify(proof, 1_000_000) == CountProof.Verdict.VERIFIED && proof.closed(),
                    "invalid proof " + mode);
        for (var proof : log.diagrams())
            check(CountProof.verify(proof, 1_000_000) == CountProof.Verdict.VERIFIED, "partial diagram " + mode);
    }

    private static void run(String mode) {
        var b = new PlanningBudget(0, 1_000_000, 1L << 22, () -> false, System::nanoTime);
        var journal = new CountProof.Journal(mode.endsWith("Tiny") ? 1 : 1L<<20);
        var other = new CountProof.Journal(1L<<20);
        var one = BigInteger.ONE;
        var rows = List.of(new ExactLinearProgram.Constraint(Map.of(0, one), BigInteger.ZERO),
                new ExactLinearProgram.Constraint(Map.of(0, one.negate()), one.negate()));
        var lo = new BigInteger[]{BigInteger.ZERO};
        var hi = new BigInteger[]{one};
        if (!mode.endsWith("Late")) b.proofJournal(journal);
        Runnable edit = () -> {
            if (mode.endsWith("Detach")) b.proofJournal(null);
            if (mode.endsWith("Replace")) b.proofJournal(other);
            if (mode.endsWith("Late")) b.proofJournal(journal);
        };
        if (mode.startsWith("cdcl")) {
            try (var s = new CountCdcl(rows, lo, hi, b, 20_000)) {
                edit.run();
                while (!s.step()) {}
                check(s.infeasible() && s.counts() == null,mode);
            }
        } else {
            try (CountContinuation.WithProof s = mode.startsWith("mdd") ?
                    new CountDecisionDiagram(rows,lo,hi,b,20_000) : mode.startsWith("sep") ?
                    new CountSeparator(rows,lo,hi,b) : new CountBoolean(rows,lo,hi,b)) {
                check(!s.step(),"missing boundary "+mode);
                edit.run();
                while (!s.step()) {}
                check(s.infeasible() && s.counts() == null,mode);
            }
        }
        check(b.reservedBytes()==0,"journal switch leaked");
        System.out.println(mode+" first="+(journal.entries().size()+journal.diagrams().size())+
                " other="+(other.entries().size()+other.diagrams().size())+" truncated="+journal.truncated());
        if (mode.endsWith("Stable"))
            check(journal.entries().size()+journal.diagrams().size()==1,"missing control");
        if (mode.endsWith("Tiny")) check(journal.truncated(),"truncation not recorded");
        replay(journal,mode);
        replay(other,mode);
    }

    public static void main(String[] args) {
        for (var mode : args.length==0 ? "boolStable boolDetach boolLate boolReplace boolTiny cdclStable cdclDetach cdclLate cdclReplace cdclTiny mddStable mddDetach mddLate mddReplace mddTiny sepStable sepDetach sepLate sepReplace sepTiny".split(" ") : args) run(mode);
    }
}
