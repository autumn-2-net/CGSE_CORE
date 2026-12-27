// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.nio.file.Files;
import java.util.*;
import java.util.concurrent.*;
import static java.math.BigInteger.*;
import static org.cgse.core.ExactLinearProgram.Constraint;
import static org.cgse.core.CountProof.Verdict.*;

// Synthetic material counts. No saved inputs, prices or witnesses.
public final class CountResidualPriceTest {
    private static void check(boolean valid) {
        if (!valid) throw new AssertionError();
    }

    private static BigInteger[] search(List<Constraint> rows, int columns, boolean physical,
                                       ExecutorService worker) throws Exception {
        var b = new PlanningBudget(0,1000000,() -> false);
        try (var arm = physical ? CountRowBalance.physical(rows,columns,b,b.remainingWork())
                                : CountRowBalance.open(rows,columns,true,b,b.remainingWork())) {
            check(arm != null);
            int step = 0;
            while (!(worker != null && (step & 1) == 1 ? worker.submit(arm::step).get() : arm.step())) {
                check(++step < 5000 && arm.prices() == null);
                b.charge(1);
            }
            check(arm.work()+step == b.searchWork());
            var y = arm.prices();
            if (y == null) return null;
            var sum = new BigInteger[columns];
            Arrays.fill(sum,ZERO);
            var rhs = ZERO;
            for (int i=0; i<rows.size(); i++) {
                check(y[i].signum() >= 0);
                var r = rows.get(i);
                rhs = rhs.add(y[i].multiply(r.upper()));
                for (var t : r.terms().entrySet()) {
                    int j = t.getKey();
                    sum[j] = sum[j].add(y[i].multiply(t.getValue()));
                }
            }
            for (var c : sum) check(physical ? c.signum() >= 0 : c.signum() == 0);
            check(rhs.signum() <= 0 && rhs.equals(arm.right()));
            return y;
        } finally {
            check(b.reservedBytes() == 0);
        }
    }

    private static List<Constraint> pair(int d) {
        return List.of(new Constraint(Map.of(0,ONE,1,ONE.negate(),2,ONE),valueOf(d)),
                       new Constraint(Map.of(0,ONE.negate(),1,ONE,2,ONE),ZERO));
    }

    private static CountProof.Certificate certificate(List<Constraint> rows, BigInteger[] y) {
        var weights = Arrays.stream(y).map(ExactRational::of).toArray(ExactRational[]::new);
        return CountProof.certificate("row_balance",3,rows,List.of(),weights,true);
    }

    private static void scope(ExecutorService worker) throws Exception {
        // Sum gives 2z <= -1. The signed point (0,0,-1) is valid.
        var rows = pair(-1);
        check(search(rows,3,false,worker) == null);
        var y = search(rows,3,true,worker);
        check(y != null && Arrays.equals(y,search(rows,3,true,null)));
        var proof = certificate(rows,y);
        check(CountProof.verify(proof,10000) == VERIFIED);
        check(CountProof.verify(proof,0) == INCOMPLETE);
        check(CountProof.verify(certificate(rows,new BigInteger[]{ONE,ZERO}),10000) != VERIFIED);
        // Sum gives 2z <= 0. Both rows are tight but x=y=z=0 is feasible.
        var tight = search(pair(0),3,true,worker);
        check(tight != null && CountProof.verify(certificate(pair(0),tight),10000) != VERIFIED);
        var coordinates = new CountRootProof.Coordinates(GraphMode.FULL,List.of(2,4,6));
        var source = new CountRootProof.Target(coordinates,proof.axioms());
        var leaf = new CountRootProof.Leaf(coordinates,proof);
        var file = Files.createTempFile("cgse-residual-", ".bin");
        try {
            CountRootProof.write(file,leaf);
            var saved = CountRootProof.read(file);
            check(CountRootProof.verify(source,saved,10000) == VERIFIED);
            var changed = new CountRootProof.Target(coordinates,certificate(pair(0),tight).axioms());
            check(CountRootProof.verify(changed,saved,10000) == INVALID);
        } finally {
            Files.deleteIfExists(file);
        }
    }

    private static void slack(ExecutorService worker) throws Exception {
        int n = 18;
        var rows = new ArrayList<Constraint>();
        // A weighted cycle of station counts with a common nonnegative
        // consumption z. An unrelated capacity row destroys cancellation.
        for (int i=0; i<n; i++) {
            rows.add(new Constraint(Map.of(i,TWO,(i+1)%n,TWO.negate(),n,TWO),ZERO));
            rows.add(new Constraint(Map.of(i,ONE),valueOf(5)));
        }
        var extra = new Constraint(Map.of(0,TWO,1,TWO,n,TWO),valueOf(40));
        rows.add(extra);
        Collections.shuffle(rows,new Random(89));
        var y = search(rows,n+1,true,worker);
        check(y != null && y[rows.indexOf(extra)].signum() == 0);
        check(Arrays.equals(y,search(rows,n+1,true,null)));
        // Only the initial table fits. The optional queue must not
        // invalidate a previous result or escape the caller's cap.
        var measure = new PlanningBudget(0,100000,() -> false);
        long bytes;
        try (var a = CountRowBalance.physical(rows,n+1,measure,100000)) {
            check(a != null);
            bytes = measure.reservedBytes();
        }
        check(measure.reservedBytes() == 0);
        var b = new PlanningBudget(0,100000,bytes,() -> false,System::nanoTime);
        try (var a = CountRowBalance.physical(rows,n+1,b,100000)) {
            check(a != null);
            while (!a.step()) {}
            if (a.prices() == null) check(a.right() == null);
            else check(Arrays.equals(a.prices(),y));
        }
        check(b.reservedBytes() == 0);
    }

    private static long propagate(long quantum, ExecutorService worker) throws Exception {
        var b = new PlanningBudget(0,100000,() -> false);
        var k = ONE.shiftLeft(93);
        var rows = List.of(new Constraint(Map.of(0,ONE.negate(),1,ONE,2,ONE),k.add(TEN)),
                           new Constraint(Map.of(0,ONE),ONE),new Constraint(Map.of(1,ONE),TEN));
        BigInteger[] lo = {valueOf(-3),ZERO,k}, hi = {ONE,valueOf(7),k};
        var mask = new BitSet();
        mask.set(0);
        try (var arm = CountTightBox.open(rows,mask,lo,hi,b,100000,quantum)) {
            check(arm != null && arm.matches(rows,lo,hi));
            mask.clear();
            hi[1] = ZERO;
            check(!arm.matches(rows,lo,hi));
            int pauses = 0;
            for (;;) {
                if (worker != null && (pauses&1) == 1)
                    worker.submit(() -> { while (!arm.step()) {} }).get();
                else while (!arm.step()) {}
                if (!arm.paused()) break;
                check(++pauses < 1000);
                b.charge(1);
                arm.resume(quantum);
            }
            check(quantum > 1 || pauses > 0);
            check(arm.work()+pauses == b.searchWork());
            check(Arrays.equals(arm.counts(),new BigInteger[]{valueOf(-3),valueOf(7),k}));
            return arm.work();
        } finally {
            check(b.reservedBytes() == 0);
        }
    }

    private static void interrupted() {
        var rows = List.of(new Constraint(Map.of(0,ONE,1,ONE),TEN));
        var m = new BitSet();
        m.set(0);
        BigInteger[] lo = {ZERO,ZERO}, hi = {TWO,TWO};
        // Mistaken equality hint. The original box contains a feasible point.
        var b = new PlanningBudget(0,10000,() -> false);
        try (var a = CountTightBox.open(rows,m,lo,hi,b,10000,10000)) {
            check(a != null);
            while (!a.step()) {}
            check(a.counts() == null);
        }
        check(b.reservedBytes() == 0);
        var tiny = new PlanningBudget(0,10000,64,() -> false,System::nanoTime);
        check(CountTightBox.open(rows,m,lo,hi,tiny,10000,1) == null && tiny.reservedBytes() == 0);
        check(CountRowBalance.physical(pair(-1),3,tiny,10000) == null && tiny.reservedBytes() == 0);
        hi[0] = valueOf(8);
        try (var a = CountTightBox.open(rows,m,lo,hi,b,10000,1)) {
            check(a != null && !a.step() && a.step() && a.paused());
            b.cancel();
            try { a.resume(1); throw new AssertionError(); }
            catch (CancellationException expected) { check(a.counts() == null && b.reservedBytes() == 0); }
        }
        check(b.reservedBytes() == 0);
    }

    public static void main(String[] args) throws Exception {
        var worker = Executors.newSingleThreadExecutor();
        try {
            scope(worker);
            slack(worker);
            check(propagate(1,worker) == propagate(100000,null));
            interrupted();
        } finally {
            worker.shutdownNow();
        }
    }
}
