// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import static java.math.BigInteger.*;

/** No reflection. RINS fixes the integral columns first. Only the last neighborhood can improve. */
public final class CountNeighborhoodReceiptTest {
    record Outcome(int extras, long allowance, long accepted, long paid, BigInteger[] witness, String trace) {}
    static Outcome run(int extras, long allowance, boolean prefix) {
        int n = extras+4, z=n-1;
        BigInteger[] low = new BigInteger[n], high = new BigInteger[n], incumbent = new BigInteger[n], cost = new BigInteger[n];
        ExactRational[] point = new ExactRational[n];
        Arrays.fill(low, ZERO); Arrays.fill(high, ONE); Arrays.fill(incumbent, ZERO); Arrays.fill(cost, ONE);
        Arrays.fill(point, ExactRational.ZERO);
        for(int i=extras;i<z;i++){
            cost[i]=valueOf(3);
            point[i]=new ExactRational(ONE,TWO);
            if (i!=extras) incumbent[i]=ONE;
        }
        cost[z]=valueOf(4); point[z]=ExactRational.ONE; incumbent[z]=ONE;
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        // Pair inequalities p+q+z>=2. z=1 needs at least two ones (cost 10);
        // z=0 needs all three (cost 9). LP optimum z=1,p=q=r=1/2 costs 17/2.
        for(int i=extras;i<z;i++) for(int j=i+1;j<z;j++)
            rows.add(new ExactLinearProgram.Constraint(Map.of(i,ONE.negate(),j,ONE.negate(),z,ONE.negate()),TWO.negate()));
        // Busy integral columns consume all eight release positions before z.
        for(int i=0;i<extras;i++) for(int j=i+1;j<extras;j++) for(int k=j+1;k<extras;k++)
            rows.add(new ExactLinearProgram.Constraint(Map.of(i,ONE,j,ONE,k,ONE),ONE));
        var b = new PlanningBudget(0, 16*allowance, 2_000_000, 0, 64L << 20, () -> false, System::nanoTime, true);
        String paidWitness="variables="+n+"->"+n+"; trial=false; witness=true;";
        try(var arm = new CountNeighborhood(rows,low,high,point,b).incumbent(incumbent,cost)) {
            long accepted = -1;
            boolean complete;
            do {
                complete=arm.step();
                if(accepted==-1 && b.diagnostics().contains(paidWitness)) {
                    accepted=b.searchWork();
                    if(prefix) break;
                }
            } while(!complete);
            return new Outcome(extras,allowance,accepted,b.searchWork(),arm.counts(),b.diagnostics());
        } finally {
            if (b.reservedBytes()!=0) throw new AssertionError("leak " + b.reservedBytes());
        }
    }
    static void verify(Outcome o) {
        BigInteger[] x=o.witness();
        if (!o.trace().contains("verified_incumbent_neighborhood; stage=3;"))
            throw new AssertionError("incorrect acceptance stage " + o.trace());
        if(x==null) throw new AssertionError("lost improving witness: "+o);
        if (x.length != o.extras() + 4) throw new AssertionError("wrong witness dimension " + x.length);
        // The strict improvement is unique. No hidden supplementary material or cost rounding.
        for(int i=0;i<x.length;i++)
            if (!x[i].equals(i>=o.extras() && i<x.length-1 ? ONE : ZERO))
                throw new AssertionError("incorrect counts "+Arrays.toString(x));
    }
    public static void main(String[] args) {
        for (int extras=8;extras<=13;extras++){
            Outcome broad=run(extras,12287,true);
            if(broad.accepted()<4096 || broad.accepted()>=12287) continue;
            Outcome at=run(extras,broad.accepted(),false);
            // No assumption that a different quota follows a particular trajectory.
            if(at.accepted()!=broad.accepted()) continue;
            Outcome control=run(extras,12287,false);
            if(control.witness()==null) continue;
            verify(control);
            verify(at);
            return;
        }
        throw new AssertionError("No matched third-arm witness at cutoff");
    }
}
