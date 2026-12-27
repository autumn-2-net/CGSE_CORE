// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import static java.math.BigInteger.*;

/** Empty MDD layer and equality of certified cost bounds both survive a global cutoff. */
public final class CountClosedFrontierTest {
    static PlanningBudget budget() {
        return new PlanningBudget(0,2_000_000,2_000_000,0,64L<<20,()->false,System::nanoTime,true);
    }
    static void diagram(String mode) {
        boolean guard = mode.equals("partial");
        BigInteger[] lo = {ZERO}, hi = {ONE};
        var rows = List.of(new ExactLinearProgram.Constraint(Map.of(0,ONE),ZERO),
                           new ExactLinearProgram.Constraint(Map.of(0,ONE.negate()),ONE.negate()));
        var b = budget();
        var journal = new CountProof.Journal(1 << 20);
        b.proofJournal(journal);
        try (var arm = new CountDecisionDiagram(rows,lo,hi,b,65536).retained()){
            if (arm.step() || arm.progress()!=0) throw new AssertionError("unexpected root state");
            // One charge to enter, two rows disprove x=0, first row disproves x=1.
            if (!mode.equals("control")) b.charge(b.remainingWork()-(guard?3:4));
            boolean done = false;
            try {
                done = arm.step();
                if (!done && !guard) done = arm.step();
            } catch (PlanningBudget.Exhausted ex) {
                if (!guard) throw new AssertionError("paid MDD layer lost, complete layers="+arm.progress(),ex);
            }
            if (guard) {
                if (arm.infeasible() || arm.counts()!=null || !journal.diagrams().isEmpty())
                    throw new AssertionError("incomplete parent set must stay unresolved");
                return;
            }
            if (!done || arm.paused() || arm.counts()!=null || !arm.infeasible() || journal.diagrams().size()!=1 ||
                    CountProof.verify(journal.diagrams().get(0),10000)!=CountProof.Verdict.VERIFIED)
                throw new AssertionError("missing independently accepted diagram proof: "+b.diagnostics());
        } finally {
            if (b.reservedBytes()!=0) throw new AssertionError("leak "+b.reservedBytes());
        }
    }
    static void hitting() {
        var b = budget();
        var costs = new BigInteger[]{valueOf(4),valueOf(3),valueOf(4)};
        var sets = List.of(BitSet.valueOf(new long[]{3}),BitSet.valueOf(new long[]{6}));
        // Selector 1 alone hits both cores for 3. Omitting it costs 4+4.
        try (var arm = new CountHittingSet(sets,costs,b,65536)) {
            boolean done=false;
            while (!done && !arm.lowerBound().equals(arm.cost())) done=arm.step();
            if (!valueOf(3).equals(arm.cost()) || !arm.lowerBound().equals(arm.cost()) ||
                    !Arrays.equals(arm.counts(),new BigInteger[]{ZERO,ONE,ZERO}))
                throw new AssertionError("unexpected optimizer state");
            b.charge(b.remainingWork());
            if (!done) {
                try { done=arm.step(); }
                catch (PlanningBudget.Exhausted e) { throw new AssertionError("objective gap already closed",e); }
            }
            if (!done || !arm.optimal() || arm.infeasible()) throw new AssertionError("lost weighted core optimum");
        } finally {
            if (b.reservedBytes()!=0) throw new AssertionError("leak "+b.reservedBytes());
        }
    }
    public static void main(String[] args) {
        if (args.length == 0) {
            for (var mode : "mdd partial control hitting".split(" ")) main(new String[]{mode});
            return;
        }

        if(args[0].equals("hitting")) hitting();
        else diagram(args[0]);
    }
}
