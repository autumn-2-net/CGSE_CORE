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
        try (var arm = CountTightFace.open(rows,prefix(marked),lo,hi,budget)) {
            check(arm != null && arm.matches(rows,lo.clone(),hi.clone()));
            int visits = 0;
            while (!(executor != null && (visits & 1) == 0 ? executor.submit(arm::step).get() : arm.step())) {
                check(arm.counts() == null);
                visits++;
                budget.charge(1); // Unrelated service between visits.
            }
            check(arm.work() + visits == budget.searchWork());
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
        check(CountTightFace.open(rows,prefix(2),lo,wide,b) == null);
        check(CountTightFace.open(rows,prefix(2),lo,new BigInteger[]{TEN,null},b) == null);
        try (var arm = CountTightFace.open(rows,prefix(2),lo,hi,b)) {
            check(arm != null && !arm.step());
            b.cancel();
            try { arm.step(); throw new AssertionError(); }
            catch (CancellationException expected) { check(arm.counts() == null); }
        }
        check(b.reservedBytes() == 0);
        var tiny = new PlanningBudget(0,10000,64,() -> false,System::nanoTime);
        check(CountTightFace.open(rows,prefix(2),lo,hi,tiny) == null && tiny.reservedBytes() == 0);
    }

    private static void handoff(ExecutorService worker) throws Exception {
        BigInteger[] lo = {ZERO,ZERO}, hi = {TEN,TEN};
        var rows = new ArrayList<Constraint>();
        equation(rows,Map.of(0,ONE,1,ONE),valueOf(4));
        equation(rows,Map.of(0,TWO,1,valueOf(5)),valueOf(17));
        rows.add(new Constraint(Map.of(0,ONE),ONE));
        var solution = new BigInteger[]{ONE,valueOf(3)};
        recover(rows, 4, lo, hi, solution, worker);
        // A separate original inequality can reject that same candidate.
        rows.add(new Constraint(Map.of(1, ONE), TWO));
        recover(rows, 4, lo, hi, null, worker);
    }

    private static void largeProduct(ExecutorService worker) throws Exception {
        // The product of the 69 independent two-value domains overflows
        // a long. The first change of free digit already permits a witness.
        int n = 70;
        BigInteger[] lo = new BigInteger[n], hi = new BigInteger[n];
        Arrays.fill(lo, ZERO);
        Arrays.fill(hi, ONE);
        var rows = new ArrayList<Constraint>();
        equation(rows, Map.of(0, ONE), ONE);
        rows.add(new Constraint(Map.of(1, ONE.negate()), ONE.negate()));
        BigInteger[] expected = lo.clone();
        expected[0] = expected[1] = ONE;
        recover(rows, 2, lo, hi, expected, worker);

        var budget = new PlanningBudget(0, 10000, () -> false);
        var mask = prefix(2);
        try (var face = CountTightFace.open(rows, mask, lo, hi, budget)) {
            check(face != null && !face.step());
            mask.clear();
            hi[1] = ZERO;
            check(!face.matches(rows, lo, hi));
            while (!face.step()) {}
            check(Arrays.equals(face.counts(), expected));
        }
        check(budget.reservedBytes() == 0);
    }

    public static void main(String[] args) throws Exception {
        var executor = Executors.newSingleThreadExecutor();
        try {
            for (int seed = 0; seed < 72; seed++) triangular(seed, seed % 7 == 0 ? executor : null);
            unpriced(executor);
            handoff(executor);
            largeProduct(executor);
        } finally {
            executor.shutdownNow();
        }
    }
}
