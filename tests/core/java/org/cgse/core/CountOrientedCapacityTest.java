// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.*;

import org.cgse.core.ExactLinearProgram.Constraint;

import static java.math.BigInteger.*;

/** Exercise row prices and reversible domain changes without player recipes. */
public final class CountOrientedCapacityTest {
    private static void check(boolean ok) {
        if (!ok) throw new AssertionError();
    }

    private static Constraint row(BitSet mirror, int rhs, int... pairs) {
        var t = new LinkedHashMap<Integer, BigInteger>();
        for (int i = 0; i < pairs.length; i += 2) {
            int j = pairs[i], a = pairs[i+1];
            t.put(j, valueOf(mirror.get(j) ? -a : a));
        }
        return new Constraint(t, valueOf(rhs));
    }

    private static void reflected(int mask, ExecutorService worker, boolean missing) throws Exception {
        // Two batches of each type must use a shared pair of machines.
        // Both machines have capacity 5 and the job costs are 2 and 3.
        // There is exactly one integral allocation, one of each per machine.
        var mirror = BitSet.valueOf(new long[]{mask});
        var rows = new ArrayList<>(List.of(
                row(mirror,-2,0,-1,1,-1), row(mirror,-2,2,-1,3,-1),
                row(mirror,5,0,2,2,3), row(mirror,5,1,2,3,3),
                row(mirror,1,0,-3,2,-1)));
        Collections.shuffle(rows,new Random(478111+mask));
        BigInteger[] lo = { ZERO,ZERO,ZERO,ZERO }, hi = { TWO,TWO,TWO,TWO };
        BigInteger[] expected = { ONE,ONE,ONE,ONE };
        for (int j = 0; j < 4; ++j) if (mirror.get(j)) {
            lo[j] = TWO.negate();
            hi[j] = ZERO;
            expected[j] = ONE.negate();
        }
        if (missing) hi[0] = null;
        var b = new PlanningBudget(0,100000,() -> false);
        try (var a = CountCarrierProjection.create(rows,lo,hi,b,1,mirror)) {
            check(a != null);
            mirror.flip(0,4);
            int i = 0;
            while (true) {
                boolean done = (i&1)==0 ? a.step() : worker.submit(a::step).get();
                if (done && !a.paused()) break;
                if (a.paused()) a.resume(1);
                check(++i < 2000 && a.counts() == null);
            }
            if (missing) check(a.counts() == null);
            else check(Arrays.equals(a.counts(),expected));
        }
        check(b.reservedBytes()==0);
    }

    private static void mirroredOffer() {
        // x=5-u, with u,y,t,r all physical nonnegative counts.
        // Prices 1,1,3,30 imply 2r <= -3, before any sign changes.
        var r = new BitSet();
        var rows = List.of(row(r,-5,0,-3,2,4,3,2), row(r,17,1,6,2,5),
                row(r,5,0,1,1,-2,2,7), row(r,-1,2,-1), row(r,5,0,1));
        var b = new PlanningBudget(0,100000,() -> false);
        try (var a = CountRowBalance.physical(rows,4,b,9000)) {
            check(a != null);
            while (!a.step()) check(a.prices()==null && a.reflected()==null);
            check(a.reflected()!=null && a.reflected().equals(BitSet.valueOf(new long[]{1})));
            var y = Arrays.stream(a.prices()).map(ExactRational::of).toArray(ExactRational[]::new);
            var cert = CountProof.certificate("row_balance",4,rows,List.of(),y,true);
            check(CountProof.verify(cert,10000) == CountProof.Verdict.VERIFIED);
        }
        check(b.reservedBytes()==0);
    }

    public static void main(String[] args) throws Exception {
        mirroredOffer();
        var worker = Executors.newSingleThreadExecutor();
        try {
            for (int mask = 0; mask < 16; ++mask) {
                reflected(mask,worker,false);
                reflected(mask,worker,true);
            }
        } finally {
            worker.shutdownNow();
        }
    }
}
