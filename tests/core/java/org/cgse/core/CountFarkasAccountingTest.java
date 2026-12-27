// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.ArrayList;
import static java.math.BigInteger.*;

/** The terminal call performs all of Farkas replay. Its charge must cover at least that replay. */
public final class CountFarkasAccountingTest {
    public static void main(String[] args) {
        for (String mode : args.length==0 ? new String[]{"lp","flow"} : args) run(mode);
    }
    static void run(String mode) {
        var b = new PlanningBudget(0, 1_000_000, 16L<<20, () -> false, System::nanoTime);
        b.proofJournal(new CountProof.Journal(1L<<20));
        int n=16;
        var zero=new BigInteger[n];
        Arrays.fill(zero, ZERO);
        long before;
        if (mode.equals("lp")) {
            // 160 columns incl. 72 artificial basics. Last pricing block consists solely of basics.
            var rows=new ArrayList<ExactLinearProgram.Constraint>();
            for (int i=1; i<=72; i++)
                rows.add(new ExactLinearProgram.Constraint(Map.of((i-1)%n,ONE), valueOf(-i)));
            try (var lp=new ExactRevisedProgram(n,rows,zero,b)) {
                do { before=b.searchWork(); } while (!lp.step());
                if (lp.result()!=ExactLinearProgram.Result.INFEASIBLE) throw new AssertionError("fixture " + b.diagnostics());
            }
        } else if (mode.equals("flow")) {
            // All capacities zero, sum(x) >= 1. The missing cut can only use the demand and the upper bounds.
            var terms=new TreeMap<Integer,BigInteger>();
            for (int i=0; i<n; i++) terms.put(i,ONE.negate());
            var rows=List.of(new ExactLinearProgram.Constraint(terms, ONE.negate()));
            try (var flow=new CountNetwork(rows,zero,zero,b)) {
                do { before=b.searchWork(); } while (!flow.step());
                if (!flow.infeasible()) throw new AssertionError("fixture " + b.diagnostics());
            }
        } else throw new AssertionError(mode);
        long paid=b.searchWork()-before;
        var p=b.proofJournal().entries().get(0);
        long[] checked={0};
        if (!p.closed() || p.farkas().isEmpty() || CountProof.verify(p,100_000,x->checked[0]+=x)!=CountProof.Verdict.VERIFIED)
            throw new AssertionError("invalid fixture proof " + p);
        if (paid < checked[0]) throw new AssertionError("final call charged less work than the replay alone");
        if (b.reservedBytes()!=0) throw new AssertionError("leak "+b.reservedBytes());
    }
}
