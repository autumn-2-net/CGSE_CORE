// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.*;

import org.cgse.core.ExactLinearProgram.Constraint;

import static java.math.BigInteger.*;

/** Check the original integer rows independently of the projected trial. */
public final class CountTightFaceTest {
    private static void check(boolean ok) {
        if (!ok) throw new AssertionError("Tight count rows");
    }

    private static BitSet prefix(int length) {
        var selected = new BitSet();
        selected.set(0, length);
        return selected;
    }

    private static void equation(List<Constraint> rows, Map<Integer,BigInteger> a, BigInteger b) {
        rows.add(new Constraint(a,b));
        var opposite = new LinkedHashMap<Integer,BigInteger>();
        a.forEach((i,c) -> opposite.put(i,c.negate()));
        rows.add(new Constraint(opposite,b.negate()));
    }

    private static long recover(List<Constraint> rows, int marked, BigInteger[] lo, BigInteger[] hi,
                                BigInteger[] expected, ExecutorService executor) throws Exception {
        var budget = new PlanningBudget(0,1_000_000,() -> false);
        long quantum = executor == null ? 1_000_000 : 1;
        try (var arm = CountTightFace.open(rows,prefix(marked),lo,hi,budget,budget.remainingWork(),quantum)) {
            check(arm != null && arm.matches(rows,lo.clone(),hi.clone()));
            int pauses = 0;
            for (;;) {
                if (executor != null && (pauses & 1) == 0)
                    executor.submit(() -> { while (!arm.step()) {} }).get();
                else while (!arm.step()) {}
                if (!arm.paused()) break;
                check(arm.counts() == null && ++pauses <= budget.searchWork());
                budget.check(); // Unrelated service between visits.
                arm.resume(quantum);
            }
            check(arm.work() + pauses == budget.searchWork());
            var point = arm.counts();
            check(Arrays.equals(point,expected));
            if (point != null) {
                for (int j = 0; j < lo.length; j++)
                    check(point[j].compareTo(lo[j]) >= 0 && point[j].compareTo(hi[j]) <= 0);
                for (var row : rows) {
                    var sum = ZERO;
                    for (var entry : row.terms().entrySet())
                        sum = sum.add(entry.getValue().multiply(point[entry.getKey()]));
                    check(sum.compareTo(row.upper()) <= 0);
                }
            }
            return arm.work();
        } finally {
            check(budget.reservedBytes() == 0);
        }
    }

    private static void triangular(int seed, ExecutorService executor) throws Exception {
        var random = new Random(seed);
        int n = 2 + seed % 9;
        var rows = new ArrayList<Constraint>();
        var lo = new BigInteger[n];
        var hi = new BigInteger[n];
        var point = new BigInteger[n];
        for (int i = 0; i < n; i++) {
            lo[i] = valueOf(random.nextInt(20) - 10);
            if (i == 0) lo[i] = lo[i].subtract(ONE.shiftLeft(145));
            hi[i] = lo[i].add(i == n-1 ? ZERO : TEN);
            point[i] = i == n-1 ? lo[i] : lo[i].add(valueOf(random.nextInt(11)));
            var a = new LinkedHashMap<Integer, BigInteger>();
            var sum = ZERO;
            for (int j = 0; j <= i; j++) {
                if (j != i && random.nextBoolean()) continue;
                var c = valueOf(random.nextInt(12) + 1);
                if (random.nextBoolean()) c = c.negate();
                a.put(j,c);
                sum = sum.add(c.multiply(point[j]));
            }
            equation(rows,a,sum);
        }
        Collections.shuffle(rows,random);
        long direct = recover(rows,rows.size(),lo,hi,point,null);
        if (executor != null) check(direct == recover(rows,rows.size(),lo,hi,point,executor));
    }

    private static void unpriced(ExecutorService executor) throws Exception {
        BigInteger[] lo = {ZERO,ZERO}, hi = {TEN,TEN};
        var rows = new ArrayList<Constraint>();
        equation(rows,Map.of(0,ONE,1,ONE),TEN);
        rows.add(new Constraint(Map.of(0,ONE),ZERO));
        BigInteger[] point = {ZERO,TEN};
        check(recover(rows,2,lo,hi,point,null) == recover(rows,2,lo,hi,point,executor));
        // The projection cannot see this row. Neither a congruent point
        // nor an exhausted trial may be used as a mathematical conclusion.
        var p = valueOf(Integer.MAX_VALUE);
        rows.add(new Constraint(Map.of(1,p),p.multiply(valueOf(9))));
        recover(rows,rows.size(),lo,hi,null,null);
        var b = new PlanningBudget(0,10000,() -> false);
        var wide = new BigInteger[]{p,TEN};
        check(CountTightFace.open(rows,prefix(2),lo,wide,b,10000,1) == null);
        check(CountTightFace.open(rows,prefix(2),lo,new BigInteger[]{TEN,null},b,10000,1) == null);
        try (var arm = CountTightFace.open(rows,prefix(2),lo,hi,b,10000,1)) {
            check(arm != null && !arm.step());
            b.cancel();
            try { arm.step(); throw new AssertionError(); }
            catch (CancellationException expected) { check(arm.counts() == null); }
        }
        check(b.reservedBytes() == 0);
        var tiny = new PlanningBudget(0,10000,64,() -> false,System::nanoTime);
        check(CountTightFace.open(rows,prefix(2),lo,hi,tiny,10000,1) == null && tiny.reservedBytes() == 0);
    }

    private static void handoff() {
        BigInteger[] lo = {ZERO,ZERO}, hi = {TEN,TEN};
        var rows = new ArrayList<Constraint>();
        equation(rows,Map.of(0,ONE,1,ONE),valueOf(4));
        equation(rows,Map.of(0,TWO,1,valueOf(5)),valueOf(17));
        rows.add(new Constraint(Map.of(0,ONE),ONE));
        var b = new PlanningBudget(0,1_000_000,() -> false);
        try (var views = CountModelViews.create(rows,lo,hi,b); var search = new CountViewSearch(views,b)) {
            // A capacity proposal that declines a nonredundant singleton
            // must yield to the other original-coordinate frontier.
            check(search.startPricedSearch(null));
            while (!search.step()) {}
            check(search.counts() == null && !search.infeasible());
            check(search.startPricedSearch(prefix(4)));
            while (!search.step()) {}
            check(Arrays.equals(search.counts(),new BigInteger[]{ONE,valueOf(3)}));
            check(!search.infeasible() && !search.startPricedSearch(prefix(4)));
        }
        check(b.reservedBytes() == 0);
    }

    public static void main(String[] args) throws Exception {
        var executor = Executors.newSingleThreadExecutor();
        try {
            for (int seed = 0; seed < 72; seed++) triangular(seed, seed % 7 == 0 ? executor : null);
            unpriced(executor);
            handoff();
        } finally {
            executor.shutdownNow();
        }
    }
}
