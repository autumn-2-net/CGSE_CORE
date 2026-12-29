// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
// Migrated from RetainedViewBatchProbe-67929fb3e4a4; original source remains in tests/probes.
package org.cgse.core;
import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicInteger;

public class HistoricalRetainedViewTest {
    static long checks,retained,parentCalls;
    static BigInteger z(long x){return BigInteger.valueOf(x);}
    static void ok(boolean b,String message){checks++;if(!b)throw new AssertionError(message);}
    static List<ExactLinearProgram.Constraint> rows(int holes){
        List<ExactLinearProgram.Constraint> rows=new ArrayList<>();
        for(int p=0;p<=holes;p++){Map<Integer,BigInteger> m=new LinkedHashMap<>();for(int h=0;h<holes;h++)m.put(p*holes+h,z(-1));rows.add(new ExactLinearProgram.Constraint(m,z(-1)));}
        for(int h=0;h<holes;h++)for(int p=0;p<=holes;p++)for(int q=p+1;q<=holes;q++)rows.add(new ExactLinearProgram.Constraint(Map.of(p*holes+h,z(1),q*holes+h,z(1)),z(1)));
        return rows;
    }
    static void run(int holes,PlanningBudget budget,int maximum,boolean testTiny)throws Exception{
        int n=holes*(holes+1);BigInteger[] lo=new BigInteger[n],hi=new BigInteger[n];Arrays.fill(lo,z(0));Arrays.fill(hi,z(1));
        var journal=new CountProof.Journal(16L<<20);budget.proofJournal(journal);
        try(var models=CountModelViews.create(rows(holes),lo,hi,budget)){
            if(models!=null){models.compileLight();try(var search=new CountViewSearch(models,budget)){
                int[] tiny = testTiny ? new int[]{1,17,511,1023} : new int[0];
                long ticks = 0;
                for (int i = 0; i < maximum + tiny.length; i++) {
                    search.resume();
                    long before = budget.threadTicks();
                    int slice = i < tiny.length ? tiny[i] : 1024;
                    CountFrontierChecks.visit(budget, slice, search::step);
                    parentCalls++;
                    ticks += budget.threadTicks() - before;
                    ok(search.work() == (ticks + PlanningBudget.WORK_SCALE - 1) / PlanningBudget.WORK_SCALE,
                            "charged work omitted or duplicated at handoff");
                    ok(search.counts() == null, "pigeonhole false SAT");
                    long pausedWork = budget.threadTicks(), pausedBytes = budget.reservedBytes();
                    boolean terminal = search.infeasible() || !search.retained();
                    ok(pausedWork == budget.threadTicks() && pausedBytes == budget.reservedBytes(),
                            "passive outcome poll performed search");
                    if (terminal) break;
                    retained++;
                }
            }}
        } catch (PlanningBudget.Exhausted | CancellationException expected) {
            if (testTiny) throw expected;
        }
        ok(budget.reservedBytes()==0,"view batch leaked resources");
        for(var p:journal.entries())ok(CountProof.verify(p,8_000_000)==CountProof.Verdict.VERIFIED,"invalid learned proof");
        for(var p:journal.derivations())ok(CountProof.verify(p,8_000_000)==CountProof.Verdict.VERIFIED,"invalid weighted proof");
    }
    public static void main(String[] args)throws Exception{
        for(int h=3;h<=7;h++)run(h,new PlanningBudget(0,2_000_000,128L<<20,()->false,System::nanoTime),180,true);
        for(int i=1;i<=80;i++){
            run(5,new PlanningBudget(0,i*79,128L<<20,()->false,System::nanoTime),80,false);
            final int cap=i*31;AtomicInteger calls=new AtomicInteger();run(5,new PlanningBudget(0,1000000,128L<<20,()->calls.incrementAndGet()>cap,System::nanoTime),80,false);
            run(5,new PlanningBudget(0,1000000,i*2000L,()->false,System::nanoTime),80,false);
        }
        ok(retained>0,"no live frontier across visits");System.out.println("PASS checks="+checks+" parentCalls="+parentCalls+" retainedHandoffs="+retained);
    }
}
