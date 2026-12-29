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
    private static long diagram(long limit, boolean partial) {
        BigInteger[] lo = {ZERO}, hi = {ONE};
        var rows = List.of(new ExactLinearProgram.Constraint(Map.of(0, ONE), ZERO),
                new ExactLinearProgram.Constraint(Map.of(0, ONE.negate()), ONE.negate()));
        var b = budget();
        var journal = new CountProof.Journal(1 << 20);
        b.proofJournal(journal);
        try (var arm = new CountDecisionDiagram(rows, lo, hi, b)) {
            if (limit != 0) b.charge(b.remainingWork() - limit);
            long before = b.searchWork();
            try {
                while (!arm.step()) {
                    if (arm.infeasible() || arm.counts() != null || !journal.diagrams().isEmpty())
                        throw new AssertionError("Incomplete parent set must stay unresolved");
                }
            } catch (PlanningBudget.Exhausted ex) {
                if (!partial || ex.limit() != PlanningBudget.Limit.SEARCH_LIMIT ||
                        arm.infeasible() || arm.counts() != null || !journal.diagrams().isEmpty())
                    throw new AssertionError("Paid MDD layer lost or unpaid proof published", ex);
                return 0;
            }
            if (partial || arm.counts() != null || !arm.infeasible() || journal.diagrams().size() != 1 ||
                    CountProof.verify(journal.diagrams().get(0), 10000) != CountProof.Verdict.VERIFIED)
                throw new AssertionError("Missing independently accepted diagram proof " + b.diagnostics());
            return b.searchWork() - before;
        } finally {
            if (b.reservedBytes() != 0) throw new AssertionError("Leak " + b.reservedBytes());
        }
    }

    static void hitting() {
        var b = budget();
        var costs = new BigInteger[]{valueOf(4),valueOf(3),valueOf(4)};
        var sets = List.of(BitSet.valueOf(new long[]{3}),BitSet.valueOf(new long[]{6}));
        // Selector 1 alone hits both cores for 3. Omitting it costs 4+4.
        try (var arm = new CountHittingSet(sets,costs,b)) {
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
        long cost = diagram(0, false);
        if (diagram(cost, false) != cost) throw new AssertionError("MDD work changed with exact budget");
        diagram(cost - 1, true);
        hitting();
    }
}
