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
        return make(amount, 0);
    }
    static PlanningBudget make(long amount, long writes) {
        var b = new PlanningBudget(0,amount,amount,writes,16L<<20, () -> false, System::nanoTime);
        b.proofJournal(new CountProof.Journal(1L<<20));
        return b;
    }
    static BigInteger[] zeros(int size) {
        var r = new BigInteger[size]; Arrays.fill(r,ZERO); return r;
    }
    static long lp(boolean warm, int count, long available, boolean shortByOne) {
        // The warm fixture publishes one N-column, N-row snapshot. The
        // child receives the same zero remaining writes as a cold start.
        long writes = warm ? PlanningBudget.units((N + 3L * N) * PlanningBudget.Operation.SCAN.ticks) : 0;
        var b = make(available, writes);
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
        if (b.cachePreparationWork() != writes || b.remainingCachePreparationWork() != 0)
            throw new AssertionError("incorrect parent snapshot admission");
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
    static long flow(long available, boolean shortByOne) {
        var b = make(available);
        var terms = new TreeMap<Integer,BigInteger>();
        for (int i = 0; i < N; i++) terms.put(i, ONE.negate());
        var rows = List.of(new ExactLinearProgram.Constraint(terms, ONE.negate()));
        try (var search = new CountNetwork(rows, zeros(N), zeros(N), b)) {
            CountFrontierChecks.finish(b, 1, search::step);
            if (search.infeasible() == shortByOne || search.counts() != null || search.work() != b.searchWork())
                throw new AssertionError("Incorrect min-cut result or charge " + b.diagnostics());
            var proofs = b.proofJournal().entries();
            if (shortByOne) {
                if (!proofs.isEmpty() || b.remainingWork() != 0) throw new AssertionError("Unpaid min-cut");
            } else {
                // Source row, every term and both interval endpoints.
                long replay = 1 + N + 2L * N;
                if (proofs.size() != 1 || !proofs.get(0).scope().equals("network_min_cut") ||
                        CountProof.verify(proofs.get(0), replay) != CountProof.Verdict.VERIFIED ||
                        CountProof.verify(proofs.get(0), replay - 1) != CountProof.Verdict.INCOMPLETE)
                    throw new AssertionError("Incorrect min-cut proof");
            }
        } finally {
            if (b.reservedBytes() != 0) throw new AssertionError("Flow leak");
        }
        return b.searchWork();
    }

    static long priced(long quantum) {
        var b=make(1_000_000);
        var rows=List.of(new ExactLinearProgram.Constraint(Map.of(0,ONE.negate(),1,ONE.negate()),ONE.negate()),
                         new ExactLinearProgram.Constraint(Map.of(0,TWO,1,valueOf(3)),ONE));
        try (var s = new CountNetwork(rows, zeros(2), new BigInteger[]{ONE, ONE}, b, 1)) {
            CountFrontierChecks.finish(b, quantum, s::step);
            if (s.work() != b.searchWork()) throw new AssertionError("Priced duplicate billing " + b.diagnostics());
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
                case "flow", "flowShort" -> {
                    long paid = flow(1_000_000, false);
                    boolean shortByOne = mode.endsWith("Short");
                    long available = shortByOne ? paid - 1 : paid;
                    if (flow(available, shortByOne) != available) throw new AssertionError("Incorrect flow payment");
                }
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
