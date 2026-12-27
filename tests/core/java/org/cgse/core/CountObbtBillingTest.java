// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.*;
import static java.math.BigInteger.*;

/** Compare the same LP alone and inside OBBT. No dependence on the LP implementation's pivot count. */
public final class CountObbtBillingTest {
    static PlanningBudget budget() {
        var b=new PlanningBudget(0,1_000_000,1_000_000,0,16L<<20,()->false,System::nanoTime,true);
        b.proofJournal(new CountProof.Journal(1L<<20));
        return b;
    }
    static ExactLinearProgram.Constraint row(BigInteger a, BigInteger rhs) {
        return new ExactLinearProgram.Constraint(Map.of(0,a),rhs);
    }
    record LP(int steps,long work) {}
    static LP control(ExactLinearProgram.Constraint input,boolean integral) {
        var b=budget();
        int steps=0;
        var rows=List.of(input,row(ONE.negate(),ZERO),row(ONE,TWO));
        try(var lp=new ExactLinearProgram(1,rows,new BigInteger[]{ONE.negate()},b)) {
            do { steps++; } while (!lp.step());
            if (lp.result()!=ExactLinearProgram.Result.OPTIMAL || lp.point()[0].integral()!=integral ||
                lp.optimumDual()==null || !lp.point()[0].ceil().equals(ONE))
                throw new AssertionError("LP fixture " + b.diagnostics());
        }
        if(steps<=1 || b.reservedBytes()!=0) throw new AssertionError("bad control");
        return new LP(steps,b.searchWork());
    }
    static boolean step(CountObbt s,PlanningBudget b,long outside) {
        b.charge(outside);
        return s.step();
    }
    static void run(String mode) throws Exception {
        boolean integral=mode.equals("witness");
        boolean moved=mode.equals("migrate");
        boolean capped=!mode.equals("full");
        boolean partial=mode.equals("short");
        boolean skip=mode.equals("skip");
        // x in [0,2], minimum 1/2 (or 1 in the integral case).
        var input=row(TWO.negate(),(integral?TWO:ONE).negate());
        LP lp=control(input,integral);
        var b=budget();
        var worker=moved?Executors.newSingleThreadExecutor():null;
        try(var s=new CountObbt(List.of(input),new BigInteger[]{ZERO},new BigInteger[]{TWO},null,b)) {
            // Build: 3 multipliers, 3 coefficients, 1 column.
            // Replay: 4 axioms, 1 active term, 1 variable, 1 rounded column.
            long mandatory=lp.work()+lp.steps();
            long target=mandatory+(integral || skip ? 0 : 7+(partial?6:7));
            long outside=0;
            boolean done=false;
            for(int j=1;j<=lp.steps();j++) {
                long noise=moved?191L+j:0L;
                if(capped && j==lp.steps()) {
                    long keep=target-(b.searchWork()-outside)+(skip?7:0)+noise;
                    long hold=b.remainingWork()-keep;
                    b.charge(hold);
                    outside+=hold;
                }
                outside+=noise;
                done=moved && j%2==0 ? worker.submit(()->step(s,b,noise)).get() : step(s,b,noise);
                if(done && j!=lp.steps()) throw new AssertionError("unexpected early end "+j);
            }
            long actual=b.searchWork()-outside;
            if(actual!=target || s.infeasible()) throw new AssertionError("missing or duplicate charge");
            if(capped && (!done || b.remainingWork()!=(skip?7:0) || !b.diagnostics().endsWith("; work="+target)))
                throw new AssertionError("incorrect OBBT receipt");
            boolean published=!partial&&!integral&&!skip;
            if (s.cuts().size()!=(published?1:0) || b.proofJournal().rounding().size()!=s.cuts().size())
                throw new AssertionError("cut or proof escaped before payment");
            if(published) {
                var proof=b.proofJournal().rounding().get(0);
                if(!s.cuts().get(0).equals(row(ONE.negate(),ONE.negate())) ||
                    CountProof.verify(proof,6)!=CountProof.Verdict.INCOMPLETE ||
                    CountProof.verify(proof,7)!=CountProof.Verdict.VERIFIED)
                    throw new AssertionError("unexpected certificate "+proof);
            }
            if(integral?!Arrays.equals(s.counts(),new BigInteger[]{ONE}):s.counts()!=null)
                throw new AssertionError("incorrect witness");
        } finally { if(worker!=null) worker.shutdownNow(); }
        if(b.reservedBytes()!=0) throw new AssertionError("leak " + b.reservedBytes());
    }
    public static void main(String[] args) throws Exception {
        for(String mode:args.length==0?new String[]{"full","exact","short","skip","witness","migrate"}:args) run(mode);
    }
}
