// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;

import org.cgse.core.ExactLinearProgram.Constraint;

import static java.math.BigInteger.*;

/** Deterministic independent checks for signed projected pairs and interrupted table search. */
public final class CountCarrierPairedRowsTest {
    record Case(List<Constraint> rows, BigInteger[] low, BigInteger[] high) {
        boolean valid(BigInteger[] x) {
            if (x == null || x.length != low.length) return false;
            for (int j = 0; j < low.length; j++)
                if (x[j].compareTo(low[j]) < 0 || x[j].compareTo(high[j]) > 0) return false;
            for (var row : rows) {
                var sum = ZERO;
                for (var t : row.terms().entrySet()) sum = sum.add(x[t.getKey()].multiply(t.getValue()));
                if (sum.compareTo(row.upper()) > 0) return false;
            }
            return true;
        }
        boolean possible() {
            // The first six variables form three pairs with sum 2. Enumerate
            // every such triple with the original box and all signed faces.
            for (int i = 0; i < 3; i++)
                for (int j = 0; j < 3; j++)
                    for (int k = 0; k < 3; k++)
                        if (valid(new BigInteger[]{valueOf(i), valueOf(2-i), valueOf(j), valueOf(2-j),
                                valueOf(k), valueOf(2-k), low[6]})) return true;
            return false;
        }
    }
    static Constraint r(long rhs, int... pairs) {
        var a = new LinkedHashMap<Integer,BigInteger>();
        for (int i=0;i<pairs.length;i+=2) if (pairs[i+1] != 0) a.put(pairs[i], valueOf(pairs[i+1]));
        return new Constraint(a, valueOf(rhs));
    }
    static Case sample(int seed) {
        var rng = new Random(seed * 1239071L);
        int fixed = rng.nextBoolean() ? -1 : 3;
        var low = new BigInteger[]{ZERO,ZERO,ZERO,ZERO,ZERO,ZERO,valueOf(fixed)};
        var high = new BigInteger[]{TWO,TWO,TWO,TWO,TWO,TWO,valueOf(fixed)};
        var rows = new ArrayList<Constraint>();
        int[] x = new int[3];
        for (int i=0;i<3;i++) {
            x[i]=rng.nextInt(3);
            if (x[i] > 0 && rng.nextBoolean()) low[2*i] = ONE;
            if (x[i] < 2 && rng.nextBoolean()) high[2*i] = ONE;
            rows.add(r(2,2*i,1,2*i+1,1));
            rows.add(r(-2,2*i+1,-1,2*i,-1));
        }
        int a = rng.nextInt(4)+1, b = -rng.nextInt(4)-1, c = 2*rng.nextInt(4)-3;
        int rhs = a*x[0] + b*x[1] + c*x[2];
        // x6 is fixed and occurs only positively, only on one face.
        // When projected away it can create an equality, an inequality pair
        // with a gap, non-opposite weights or an inconsistent interval.
        rows.add(r(rhs + 3*fixed + (seed%4 == 1 ? 1 : 0),0,a,2,b,4,c,6,3));
        int change = seed%4 == 2 ? 2 : 0;
        rows.add(r(-rhs + change*x[2] - (seed%4 == 3 ? 1 : 0),4,-c+change,0,-a,2,-b));
        if (seed%5==0) rows.add(rows.get(6));
        if (seed%7==0) {
            // Same support and same RHS as the reverse of 2*x0-2*x2.
            // Perturb both coefficients so the second face admits extra slack.
            rows.add(r(2*x[0] - 2*x[1],0,2,2,-2));
            rows.add(r(2*x[1] - 2*x[0],0,-3,2,1));
        }
        rows.add(r(fixed,6,1));
        rows.add(r(-fixed,6,-1));
        Collections.shuffle(rows,rng);
        return new Case(rows,low,high);
    }
    private static void require(boolean x) {
        if (!x) throw new AssertionError();
    }
    record Outcome(boolean hit, long spent, long peak, boolean exhausted, boolean cancelled) {}
    static Outcome run(Case m, int work, long bytes, int quantum, int cancelAt) {
        var b = new PlanningBudget(0,work,work,8192,bytes,()->false,System::nanoTime);
        boolean hit = false, exhausted = false, cancelled = false;
        try (var p=CountCarrierProjection.create(m.rows,m.low,m.high,b,quantum)) {
            if (p != null) {
                for (int i=0; ; i++) {
                    if (i==cancelAt) b.cancel();
                    if (p.paused()) p.resume(quantum);
                    while (!p.step()) {}
                    if (!p.paused()) break;
                    require(p.counts()==null);
                }
                if (p.counts()!=null) {
                    require(m.valid(p.counts()));
                    var changed=p.counts();
                    changed[0]=valueOf(1000);
                    require(m.valid(p.counts()));
                    hit = true;
                }
            }
        } catch (PlanningBudget.Exhausted e) {
            exhausted = true;
        } catch (CancellationException e) {
            cancelled = true;
        } finally {
            require(b.reservedBytes()==0 && b.peakBytes()<=bytes);
        }
        return new Outcome(hit,b.searchWork(),b.peakBytes(),exhausted,cancelled);
    }
    public static void main(String[] args) {
        int yes=0,no=0,hits=0;
        for (int i=0;i<768;i++) {
            Case m=sample(i);
            boolean sat=m.possible();
            if (sat) yes++; else no++;
            Outcome a = run(m,524288,32L<<20,1,-1);
            Outcome b = run(m,524288,32L<<20,524288,-1);
            if (a.hit) hits++;
            if (!a.equals(b)||a.hit!=sat||a.exhausted||a.cancelled)
                throw new AssertionError("case "+i+" sat="+sat+" a="+a+" b="+b);
        }
        Case first=sample(2);
        Outcome paid = run(first,524288,32L<<20,1,-1);
        int interrupted=0, constrained=0, stops=0;
        try {
            run(first,524288,0,1,-1);
            throw new AssertionError("zero memory accepted");
        } catch (IllegalArgumentException expected) { /* No zero-byte workspace. */ }
        for (long cap=1;cap<paid.peak()+8192;cap+=257) {
            Outcome z = run(first,524288,cap,1,-1);
            if (!z.hit()) constrained++;
        }
        for (int limit=1;limit<paid.spent()+4;limit++) {
            var z=run(first,limit,32L<<20,1,-1);
            if (z.exhausted()||!z.hit()) stops++;
        }
        for (int t=0;t<paid.spent()+2;t++) {
            var z=run(first,524288,32L<<20,1,t);
            if (z.cancelled()) interrupted++;
            else require(z.hit());
        }
        require(interrupted>0&&constrained>0&&stops>0);
        System.out.println("exact_sat="+yes+" exact_unsat="+no+" witnesses="+hits+
                " memory_declines="+constrained+" work_stops="+stops+" cancel="+interrupted+" "+paid);
    }
}
