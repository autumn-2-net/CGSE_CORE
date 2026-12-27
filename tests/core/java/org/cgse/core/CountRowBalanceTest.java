// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.FutureTask;

import static java.math.BigInteger.*;
import static org.cgse.core.ExactLinearProgram.Constraint;

public final class CountRowBalanceTest {
    private static void check(boolean valid) {
        if (!valid) throw new AssertionError();
    }

    private static Constraint edge(int i, int j, long factor, int limit) {
        var a = valueOf(factor);
        return new Constraint(Map.of(i,a,j,a.negate()),a.multiply(valueOf(limit)));
    }

    private static List<Constraint> ring(long p, long q, long r, int rhs) {
        return List.of(edge(0,1,p,0), edge(1,2,q,0), edge(2,0,r,rhs),
                new Constraint(Map.of(0,valueOf(71),1,ONE),valueOf(500)));
    }

    private static BigInteger[] prices(List<Constraint> rows, boolean migrate) throws Exception {
        var budget = new PlanningBudget(0,100000,()->false);
        try (var trial = CountRowBalance.open(rows,3,true,budget,budget.remainingWork())) {
            check(trial != null);
            int steps = 0;
            for (;;) {
                boolean done;
                if (migrate && steps % 4 == 1) {
                    var onWorker = new FutureTask<>(trial::step);
                    var thread = new Thread(onWorker);
                    thread.start();
                    thread.join();
                    done = onWorker.get();
                } else done = trial.step();
                if (done) break;
                check(++steps < 500 && trial.prices() == null);
                budget.charge(1);
            }
            check(trial.work()+steps == budget.searchWork());
            var prices = trial.prices();
            if (prices != null) {
                var sum = new BigInteger[]{ZERO,ZERO,ZERO};
                var rhs = ZERO;
                for (int i=0; i<rows.size(); i++) {
                    var row = rows.get(i);
                    check(prices[i].signum() >= 0);
                    rhs = rhs.add(prices[i].multiply(row.upper()));
                    for (var term : row.terms().entrySet()) {
                        int j = term.getKey();
                        sum[j] = sum[j].add(term.getValue().multiply(prices[i]));
                    }
                }
                check(rhs.equals(trial.right()) && rhs.signum() <= 0 && Arrays.stream(sum).allMatch(ZERO::equals));
            }
            return prices;
        } finally {
            check(budget.reservedBytes() == 0);
        }
    }

    // All columns have both signs and admit each row separately.
    // The unused fourth capacity prevents the unit prices from balancing.
    private static void surplus() throws Exception {
        var minus = ONE.negate();
        var extra = new Constraint(Map.of(0,ONE,1,ONE,2,ONE),TEN);
        for (int slack = -1; slack <= 1; slack++) {
            var rows = new ArrayList<>(List.of(
                    new Constraint(Map.of(0,TWO,1,minus,2,minus),valueOf(slack)),
                    new Constraint(Map.of(0,minus,1,TWO,2,minus),ZERO),
                    new Constraint(Map.of(0,minus,1,minus,2,TWO),ZERO),
                    extra));
            for (int i = 0; i < rows.size(); i++) {
                Collections.rotate(rows,1);
                var y = prices(rows,false);
                check(Arrays.equals(y,prices(rows,true)));
                if (slack > 0) {
                    check(y == null);
                    continue;
                }
                check(y != null && y[i].signum() == 0);
                var weights = Arrays.stream(y).map(ExactRational::of).toArray(ExactRational[]::new);
                var proof = CountProof.certificate("balanced_surplus",3,rows,List.of(),weights,true);
                check(CountProof.verify(proof,10000) == (slack < 0
                        ? CountProof.Verdict.VERIFIED : CountProof.Verdict.INVALID));
                weights[i] = ExactRational.of(ONE);
                var corrupt = CountProof.certificate("balanced_surplus",3,rows,List.of(),weights,true);
                check(CountProof.verify(corrupt,10000) == CountProof.Verdict.INVALID);
            }
        }
    }

    public static void main(String[] args) throws Exception {
        surplus();
        var negative = ring(2,3,5,-1);
        var y = prices(negative,false);
        check(y!=null && y[0].signum()>0 && y[3].signum()==0);
        check(Arrays.equals(y,prices(negative,true)));
        var weights = Arrays.stream(y).map(ExactRational::of).toArray(ExactRational[]::new);
        var leaf = CountProof.certificate("row_balance",3,negative,List.of(),weights,true);
        check(CountProof.verify(leaf,10000) == CountProof.Verdict.VERIFIED);
        check(CountProof.verify(leaf,1) == CountProof.Verdict.INCOMPLETE);
        weights[0] = ExactRational.ZERO;
        var wrong = CountProof.certificate("row_balance",3,negative,List.of(),weights,true);
        check(CountProof.verify(wrong,10000) == CountProof.Verdict.INVALID);
        check(prices(ring(2,3,5,0),false) != null);
        check(prices(ring(2,3,5,1),false) == null);
        check(prices(ring(4_000_000_007L,4_000_000_009L,4_000_000_011L,-1),false)==null);
        check(prices(ring(Long.MAX_VALUE,1,1,-1),false)==null);
        var projected = List.of(
                new Constraint(Map.of(0,ONE,1,valueOf(-2),2,TEN),valueOf(6)),
                new Constraint(Map.of(0,ONE.negate(),1,valueOf(2),2,ONE),valueOf(4)),
                new Constraint(Map.of(2,ONE.negate()),ONE.negate()));
        var lifted = prices(projected,false);
        check(lifted!=null && lifted[2].equals(valueOf(11)));
        var tiny = new PlanningBudget(0,10000,64,()->false,System::nanoTime);
        check(CountRowBalance.open(negative,3,true,tiny,10000)==null && tiny.reservedBytes()==0);
        var budget = new PlanningBudget(0,10000,()->false);
        try(var trial=CountRowBalance.open(negative,3,true,budget,10000)) {
            check(trial!=null && !trial.step());
            budget.cancel();
            try { trial.step(); throw new AssertionError(); }
            catch(CancellationException expected) { check(trial.prices()==null); }
        }
        check(budget.reservedBytes()==0);
    }
}
