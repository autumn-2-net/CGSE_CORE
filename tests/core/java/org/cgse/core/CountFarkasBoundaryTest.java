// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import static java.math.BigInteger.*;

/** Equality at the payment boundary, one unit short, and two cooperative slice sizes. */
public final class CountFarkasBoundaryTest {
    static final int N = 16;
    static PlanningBudget make(long amount) {
        var b = new PlanningBudget(0,amount,amount,0,16L<<20, () -> false, System::nanoTime,true);
        b.proofJournal(new CountProof.Journal(1L<<20));
        return b;
    }
    static BigInteger[] zeros(int size) {
        var r = new BigInteger[size]; Arrays.fill(r,ZERO); return r;
    }
    static void check(PlanningBudget b, String scope, long before, long prior, long replay, boolean shortByOne) {
        long paid = b.searchWork()-before;
        if (paid!=prior+replay-(shortByOne?1:0) || b.remainingWork()!=0)
            throw new AssertionError("incorrect charge " + b.diagnostics());
        var proofs = b.proofJournal().entries();
        if (shortByOne) {
            if (!proofs.isEmpty()) throw new AssertionError("unpaid certificate " + proofs);
        } else {
            if (proofs.size()!=1 || !proofs.get(0).scope().equals(scope))
                throw new AssertionError("wrong proof " + proofs);
            long[] charged = {0};
            if (CountProof.verify(proofs.get(0), 100_000, x->charged[0]+=x)!=CountProof.Verdict.VERIFIED ||
                charged[0]!=replay) throw new AssertionError("independent replay mismatch");
        }
    }
    static long lp(boolean warm, int count, long available, boolean shortByOne) {
        var b = make(available);
        var rows=new ArrayList<ExactLinearProgram.Constraint>();
        var objective=zeros(N);
        ExactLinearProgram.Basis snapshot=null;
        if (warm) {
            // Slack basis is identity. A single extra negative RHS makes it dual feasible only.
            for (int i=0; i<N; i++) rows.add(new ExactLinearProgram.Constraint(Map.of(i,ONE),ONE));
            try (var parent=new ExactRevisedProgram(N,List.copyOf(rows),objective,b)) {
                while(!parent.step()) {}
                if(parent.result()!=ExactLinearProgram.Result.OPTIMAL) throw new AssertionError("parent basis");
                snapshot=parent.snapshot();
            }
            if(snapshot==null) throw new AssertionError("no snapshot");
            rows.add(new ExactLinearProgram.Constraint(Map.of(0,ONE),ONE.negate()));
        } else {
            for (int i=1; i<=count; i++) rows.add(new ExactLinearProgram.Constraint(Map.of((i-1)%N,ONE),valueOf(-i)));
        }
        int m=rows.size();
        try (var ancestor=snapshot; var child=new ExactRevisedProgram(N,rows,objective,b,ancestor)) {
            while (!child.step()) {}
            if (child.hot() != warm) throw new AssertionError("basis was not reconstructed " + b.diagnostics());
            var expected = shortByOne ? ExactLinearProgram.Result.UNKNOWN : ExactLinearProgram.Result.INFEASIBLE;
            if (child.result() != expected || (child.certificate() == null) != shortByOne)
                throw new AssertionError("LP result/certificate " + b.diagnostics());
            var proofs = b.proofJournal().entries();
            if (shortByOne) {
                if (!proofs.isEmpty() || b.remainingWork() != 0) throw new AssertionError("unpaid contradiction");
            } else {
                if (proofs.size() != 1 || !proofs.get(0).closed()) throw new AssertionError("missing certificate");
                // Every row has one coefficient. The pure dual replay checks
                // each row and term even if its multiplier happens to be zero.
                long replay = 2L * m;
                if (CountProof.verify(proofs.get(0), replay) != CountProof.Verdict.VERIFIED ||
                        CountProof.verify(proofs.get(0), replay - 1) != CountProof.Verdict.INCOMPLETE)
                    throw new AssertionError("dual replay accounting");
            }
        }
        if (b.reservedBytes() != 0) throw new AssertionError("LP leak");
        return b.searchWork();
    }
    static void boundary(boolean warm, int count) {
        long paid = lp(warm, count, 1_000_000, false);
        if (lp(warm, count, paid, false) != paid || lp(warm, count, paid - 1, true) != paid - 1)
            throw new AssertionError("incorrect request payment");
    }
    static void flow(boolean shortByOne) {
        var b=make(1_000_000);
        var terms = new TreeMap<Integer,BigInteger>();
        for(int i=0;i<N;i++) terms.put(i,ONE.negate());
        var rows=List.of(new ExactLinearProgram.Constraint(terms,ONE.negate()));
        try(var s=new CountNetwork(rows,zeros(N),zeros(N),b)) {
            if(s.step()) throw new AssertionError("bad flow fixture " + b.diagnostics());
            // step + source edge + sink-side reverse and slack reverse + two column scans.
            long prior=1+3+2L*N, replay=1+N+2L*N;
            b.charge(b.remainingWork()-prior-replay+(shortByOne?1:0));
            long before=b.searchWork(), arm=s.work();
            if(!s.step() || s.infeasible()==shortByOne || s.counts()!=null || s.paused())
                throw new AssertionError("flow terminal result " + b.diagnostics());
            check(b,"network_min_cut",before,prior,replay,shortByOne);
            if(s.work()-arm!=b.searchWork()-before) throw new AssertionError("flow charged twice");
        }
        if(b.reservedBytes()!=0) throw new AssertionError("flow leak");
    }
    static long priced(long quantum) {
        var b=make(1_000_000);
        var rows=List.of(new ExactLinearProgram.Constraint(Map.of(0,ONE.negate(),1,ONE.negate()),ONE.negate()),
                         new ExactLinearProgram.Constraint(Map.of(0,TWO,1,valueOf(3)),ONE));
        try(var s=new CountNetwork(rows,zeros(2),new BigInteger[]{ONE,ONE},b,1,quantum)) {
            do {
                if(s.paused()) s.resume(quantum);
                while(!s.step()) {}
                if(s.work()!=b.searchWork()) throw new AssertionError("priced duplicate billing " + b.diagnostics());
            } while (s.paused());
            if(!s.infeasible() || s.counts()!=null || b.proofJournal().entries().size()!=1)
                throw new AssertionError("price not certified " + b.diagnostics());
            var proof=b.proofJournal().entries().get(0);
            if(!proof.scope().equals("network_resource") || CountProof.verify(proof,100_000)!=CountProof.Verdict.VERIFIED)
                throw new AssertionError("bad price proof");
        }
        if(b.reservedBytes()!=0) throw new AssertionError("price leak");
        return b.searchWork();
    }
    public static void main(String[] args) {
        for(String mode : args.length==0 ? new String[]{"lp", "dual", "flow", "flowShort", "wide", "priced"} : args) {
            switch(mode) {
                case "lp", "dual" -> boundary(mode.equals("dual"), 72);
                case "flow", "flowShort" -> flow(mode.endsWith("Short"));
                case "wide" -> boundary(false, 323);
                case "priced" -> {
                    long one=priced(1), longer=priced(32_768);
                    if(one!=longer) throw new AssertionError("repeated replay " + one + " vs " + longer);
                }
                default -> throw new AssertionError(mode);
            }
        }
    }
}
