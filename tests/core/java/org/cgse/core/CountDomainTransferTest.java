// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import static java.math.BigInteger.*;

/** Terminal CDCL verification, domain decoding and optional implication export are separate boundaries. */
public final class CountDomainTransferTest {
    private record Case(List<ExactLinearProgram.Constraint> rows, BigInteger[] lo, BigInteger[] hi, int copies) {
        long decode() { return lo.length + rows.stream().mapToLong(r -> r.terms().size()).sum(); }
    }
    private record Paid(long cdcl, int lastStep) {}
    private static Case fixture(int copies) {
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        for (int k=0; k<copies; k++) {
            int x=2*k,y=x+1;
            // x+y>=1, y<=x imply x=1. Both polarities of y are feasible.
            rows.add(new ExactLinearProgram.Constraint(Map.of(x,ONE.negate(),y,ONE.negate()),ONE.negate()));
            rows.add(new ExactLinearProgram.Constraint(Map.of(x,ONE.negate(),y,ONE),ZERO));
            // Redundant hard bounds bias the initial polarity toward x=0,
            // forcing a genuine CDCL conflict before a solution is found.
            rows.add(new ExactLinearProgram.Constraint(Map.of(x,ONE),ONE));
            rows.add(new ExactLinearProgram.Constraint(Map.of(x,TWO),TWO));
        }
        BigInteger[] lo=new BigInteger[2*copies], hi=new BigInteger[lo.length];
        Arrays.fill(lo,ZERO); Arrays.fill(hi,ONE);
        return new Case(rows,lo,hi,copies);
    }
    private static void verify(Case f, BigInteger[] x){
        if(x==null || x.length!=f.lo.length) throw new AssertionError("missing count vector");
        for(int i=0;i<x.length;i++)
            if(!x[i].equals(ONE) && (i%2==0 || !x[i].equals(ZERO)))
                throw new AssertionError("invalid count vector: "+Arrays.toString(x));
    }
    private static Paid run(Case f, String mode, Paid reference) {
        var b = new PlanningBudget(0, 2_000_000, 64L << 20, () -> false, System::nanoTime);
        long pinned=0;
        try (var s = new CountDomainSearch(f.rows,f.lo,f.hi,b)) {
            int step=0;
            boolean done=false, exhausted=false;
            while(!done) {
                step++;
                if (reference!=null && step==reference.lastStep()) {
                    if(mode.equals("memory")){
                        pinned=b.availableBytes();
                        b.reserve(pinned);
                    } else {
                        long stop=reference.cdcl()+switch(mode){
                            case "decode" -> 0;
                            case "verify" -> f.decode()-1;
                            case "publish" -> f.decode();
                            case "second" -> f.decode()+1;
                            default -> throw new IllegalArgumentException(mode);
                        };
                        if(stop<b.searchWork()) throw new AssertionError("terminal prefix changed");
                        b.charge(b.remainingWork()-(stop-b.searchWork()));
                    }
                }
                try {done=s.step();}
                catch(PlanningBudget.Exhausted limit) { exhausted=true; break; }
            }
            // Decoding pays one check per ordered literal and one per
            // original nonzero. No log text or arbitrary pause is required.
            var out = new Paid(b.searchWork() - f.decode(), step);
            if(s.infeasible()) throw new AssertionError("positive child status mismatch");
            if(mode.equals("decode") || mode.equals("verify")){
                if(!exhausted || done || s.counts()!=null) throw new AssertionError("unverified decoded counts exposed");
            } else {
                if(!done || exhausted) throw new AssertionError("paid vector lost to optional conflict export");
                verify(f,s.counts());
            }
            return out;
        } finally {
            b.release(pinned);
            if(b.reservedBytes()!=0) throw new AssertionError("leak "+b.reservedBytes());
        }
    }
    public static void main(String[] args) {
        if (args.length == 0) {
            for (var mode : "control decode verify publish second memory".split(" ")) main(new String[]{mode});
            return;
        }

        String mode=args[0];
        var f=fixture(mode.equals("second")?2:1);
        var control = new PlanningBudget(0, 2_000_000, 64L << 20, () -> false, System::nanoTime);
        try (var child = new CountCdcl(f.rows, f.lo, f.hi, control)) {
            while (!child.step()) {}
            verify(f, child.counts());
            if (child.learnedConflicts().size() < f.copies)
                throw new AssertionError("fixture must exercise optional implication transfer");
        }
        if (control.reservedBytes() != 0) throw new AssertionError("child leaked");
        var reference=run(f,"control",null);
        if(!mode.equals("control")) run(f,mode,reference);
    }
}
