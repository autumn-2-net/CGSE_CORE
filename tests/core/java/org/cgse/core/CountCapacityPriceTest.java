// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.*;

import static java.math.BigInteger.*;
import static org.cgse.core.ExactLinearProgram.Constraint;
import static org.cgse.core.CountProof.Verdict.*;

/** Synthetic allocation models with no private recipe data. */
public final class CountCapacityPriceTest {
    private static void check(boolean ok) {
        if (!ok) throw new AssertionError();
    }

    // Material counts x,y, final operation t and a one-way consumable z.
    // With all prices lifted, the selected constraints imply 2z <= -3.
    private static List<Constraint> capacity(int first) {
        return List.of(new Constraint(Map.of(0,valueOf(3),2,valueOf(4),3,TWO),valueOf(first)),
                new Constraint(Map.of(1,valueOf(6),2,valueOf(5)),valueOf(17)),
                new Constraint(Map.of(0,ONE.negate(),1,TWO.negate(),2,valueOf(7)),ZERO),
                new Constraint(Map.of(2,ONE.negate()),ONE.negate()));
    }

    private static CountProof.Certificate certificate(List<Constraint> rows, BigInteger[] prices) {
        var y = Arrays.stream(prices).map(ExactRational::of).toArray(ExactRational[]::new);
        return CountProof.certificate("row_balance",4,rows,List.of(),y,true);
    }

    private static BigInteger[] offer(List<Constraint> rows, boolean physical, long cap,
                                      ExecutorService worker) throws Exception {
        var budget = new PlanningBudget(0,cap,() -> false);
        try (var arm = physical ? CountRowBalance.physical(rows,4,budget)
                                : CountRowBalance.open(rows,4,true,budget)) {
            if (arm == null) return null;
            int steps = 0;
            while (!(worker != null && (steps&1) == 0 ? worker.submit(arm::step).get() : arm.step())) {
                check(++steps < 2000 && arm.prices() == null && arm.right() == null);
                budget.charge(1);
            }
            check(budget.searchWork() == arm.work() + steps);
            if (arm.prices() == null || arm.right().signum() >= 0) return null;
            var proof = certificate(rows,arm.prices());
            check(CountProof.verify(proof,0) == INCOMPLETE);
            check(CountProof.verify(proof,10000) == VERIFIED);
            return arm.prices();
        } catch (PlanningBudget.Exhausted stop) {
            if (stop.limit() != PlanningBudget.Limit.SEARCH_LIMIT) throw stop;
            return null;
        } finally {
            check(budget.reservedBytes() == 0);
        }
    }

    private static void scope(ExecutorService worker) throws Exception {
        var rows = new ArrayList<>(capacity(10));
        var y = offer(rows,true,10000,null);
        check(y != null);
        // Signed counters admit (3,2,1,-2). Explicitly allowing z >= -2
        // does not authorize the nonnegative view for signed coordinates.
        check(offer(rows,false,10000,null) == null);
        rows.add(new Constraint(Map.of(3,ONE.negate()),TWO));
        check(offer(rows,false,10000,worker) == null);
        rows.remove(rows.size()-1);
        for (int omitted = 0; omitted < rows.size(); omitted++) {
            // Omitting the terminal premise permits all zero. Dropping
            // either capacity or the demand also restores feasibility.
            var part = new ArrayList<>(rows);
            part.remove(omitted);
            check(offer(part,true,10000,null) == null);
        }
        var changed = capacity(13);
        check(offer(changed,true,10000,null) == null);
        check(CountProof.verify(certificate(changed,y),10000) != VERIFIED);
        var altered = y.clone();
        altered[3] = ZERO;
        check(CountProof.verify(certificate(rows,altered),10000) != VERIFIED);
        // A projected support must not silently gain an implicit premise.
        var coordinates = new CountRootProof.Coordinates(GraphMode.FULL,List.of(8,3,7,5));
        var exact = certificate(rows,y);
        var leaf = new CountRootProof.Leaf(coordinates,exact);
        check(CountRootProof.verify(new CountRootProof.Target(coordinates,exact.axioms()),leaf,10000) == VERIFIED);
        check(CountRootProof.verify(new CountRootProof.Target(coordinates,
                exact.axioms().subList(0,3)),leaf,10000) == INVALID);
        var shifted = new CountRootProof.Coordinates(GraphMode.FULL,List.of(8,3,7,4));
        check(CountRootProof.verify(new CountRootProof.Target(shifted,exact.axioms()),leaf,10000) == INVALID);
        var rng = new Random(478151);
        for (int i=0; i<12; i++) {
            Collections.shuffle(rows,rng);
            var direct = offer(rows,true,10000,null);
            check(direct != null && Arrays.equals(direct,offer(rows,true,10000,worker)));
        }
        // Only complete certificates may survive an interrupted search.
        for (int q=1; q<=256; q++)
            check(offer(changed,true,q,null) == null);
    }

    private static void wide() throws Exception {
        var n = ONE.shiftLeft(44);
        var rows = List.of(new Constraint(Map.of(0,n,2,ONE),ONE),
                new Constraint(Map.of(1,n,2,ONE),ONE),
                new Constraint(Map.of(0,ONE.negate(),1,ONE.negate(),2,n),ZERO),
                new Constraint(Map.of(2,ONE.negate()),ZERO));
        // x=y=t=z=0 satisfies the original model. A rate times an
        // aggregate coefficient exceeds signed long during recovery.
        check(offer(rows,true,10000,null) == null);
        var b = new PlanningBudget(0,10000,64,() -> false,System::nanoTime);
        check(CountRowBalance.physical(rows,4,b) == null && b.reservedBytes() == 0);
        var cancel = new PlanningBudget(0,10000,() -> false);
        try (var a = CountRowBalance.physical(capacity(10),4,cancel)) {
            check(a != null && !a.step());
            cancel.cancel();
            try { a.step(); throw new AssertionError(); }
            catch (CancellationException expected) { check(a.prices() == null); }
        }
        check(cancel.reservedBytes() == 0);
    }

    public static void main(String[] args) throws Exception {
        var worker = Executors.newSingleThreadExecutor();
        try {
            scope(worker);
            wide();
        } finally {
            worker.shutdownNow();
        }
    }
}
