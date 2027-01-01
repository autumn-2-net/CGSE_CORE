// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
// Migrated from BudgetSafeProbe-c3aa3d0160e9; immutable original remains under tests/probes.
package org.cgse.core;
import java.util.*;
import java.util.concurrent.*;

public final class HistoricalBudgetSafeTest {
    static int assertions, threaded;
    static final long SATURATED=PlanningBudget.units(Long.MAX_VALUE);
    static void check(boolean yes,String why){assertions++;if(!yes)throw new AssertionError(why);}
    static PlanningBudget budget(long work){return new PlanningBudget(0,work,64L<<20,()->false,System::nanoTime);}
    static void expectLimit(Runnable r){try{r.run();throw new AssertionError("expected search limit");}catch(PlanningBudget.Exhausted e){check(e.limit()==PlanningStatus.Stop.SEARCH_LIMIT,"wrong limit");}}
    static void ordinary(long units,int scans) {
        long cap=units+100_000_000;
        var b=budget(cap);b.threadWork();b.charge(units);
        int fraction=0;
        for(int i=0;i<scans;i++) fraction+=b.operation(PlanningBudget.Operation.SCAN,0);
        long start=b.threadWork(),ticks=0;Random random=new Random(441771);
        for(int i=0;i<50000;i++){
            int kind=random.nextInt(5),bits=random.nextInt(4096),amount;
            if(kind==0){b.charge(1);amount=16;}else if(kind==1){amount=random.nextInt(97);b.charge(amount);amount*=16;}else{
                var op=PlanningBudget.Operation.values()[kind-2];amount=b.operation(op,bits);
                int words=(int)Math.max(1,Math.min(32,(bits+63L)/64));check(amount==op.ticks*(op==PlanningBudget.Operation.SCAN?1:words),"operation weight");
            }
            ticks+=amount;long expected=units+(fraction+ticks+15)/16;
            check(b.nodes()==expected,"global arithmetic");check(b.threadWork()==expected,"modulo clock");
            check(b.threadWork()-start==(fraction+ticks+15)/16-(fraction==0?0:1),"clock delta");
            check(b.remainingWork()==cap-b.nodes(),"remaining");check(b.threadSearchTicks()==16*units+fraction+ticks,"exact worker ticks");
        }
    }
    static void sticky()throws Exception{
        for(boolean bulk:new boolean[]{false,true}){
            var b=budget(Long.MAX_VALUE);long initial=b.threadWork();
            if(!bulk)b.charge(Long.MAX_VALUE/16);
            // The successful CAS commits the saturated suffix once to both
            // the request and the exact worker ledger. Retry must add zero.
            long before=b.threadWork();expectLimit(()->{if(bulk)b.charge(Long.MAX_VALUE/16+1);else b.charge(1);});
            check(b.nodes()==SATURATED&&b.remainingWork()==0,"overflow not saturated");
            check(b.threadWork()-initial==SATURATED && b.threadSearchTicks()==Long.MAX_VALUE &&
                    b.threadWork()-before==(bulk?SATURATED:1),"saturated suffix not attributed exactly once");
            for(int i=0;i<50;i++){expectLimit(() -> b.charge(1));expectLimit(()->b.charge(0));expectLimit(()->b.charge(Long.MAX_VALUE/16));expectLimit(()->b.operation(PlanningBudget.Operation.SCAN,0));check(b.nodes()==SATURATED&&b.remainingWork()==0&&b.threadWork()-initial==SATURATED&&b.threadSearchTicks()==Long.MAX_VALUE,"overflow reopened");}
            var next=budget(100);long start=next.threadWork();next.charge(47);check(next.threadWork()-start==47&&next.nodes()==47,"later request stopped clock");
        }
        var valid=budget(100);try{valid.charge(-1);throw new AssertionError("negative work accepted");}catch(IllegalArgumentException ok){}valid.charge(1);check(valid.nodes()==1,"negative input poisoned unrelated valid work");
    }
    static void ordinaryCap(){
        var b=budget(10);b.charge(10);expectLimit(() -> b.charge(1));check(b.nodes()==11&&b.remainingWork()==0,"changed ordinary overshoot");expectLimit(() -> b.charge(1));check(b.nodes()==12,"ordinary overshoot must keep old accounting");
    }
    static void concurrent()throws Exception{
        var pool=Executors.newFixedThreadPool(8);
        try{for(int round=0;round<100;round++){
            int workers=1+(round%8),limit=41+round;var b=budget(limit);var gate=new CountDownLatch(1);var jobs=new ArrayList<Future<long[]>>();
            for(int t=0;t<workers;t++)jobs.add(pool.submit(()->{gate.await();long start=b.threadWork();int accepted=0;while(true){try{b.charge(1);accepted++;}catch(PlanningBudget.Exhausted e){break;}}long delta=b.threadWork()-start;var next=budget(20);long after=next.threadWork();next.charge(7);return new long[]{accepted,delta,next.threadWork()-after};}));
            gate.countDown();long accepted=0,delta=0;for(var f:jobs){var v=f.get();accepted+=v[0];delta+=v[1];check(v[2]==7,"worker next-request progress");threaded++;}
            check(accepted==limit,"concurrent successful work crossed cap");check(b.nodes()==limit+workers,"concurrent charges lost");check(delta==b.nodes(),"worker clock charges lost");check(b.remainingWork()==0,"concurrent remaining");
        }
        var b=budget(Long.MAX_VALUE);b.charge(Long.MAX_VALUE/16-10);var jobs=new ArrayList<Future<Boolean>>();var gate=new CountDownLatch(1);
        for(int t=0;t<8;t++)jobs.add(pool.submit(()->{gate.await();for(int i=0;i<20;i++)try{b.charge(8);}catch(PlanningBudget.Exhausted e){return b.nodes()>=0&&b.remainingWork()==0;}return false;}));gate.countDown();for(var f:jobs)check(f.get(),"concurrent overflow");check(b.nodes()==SATURATED&&b.remainingWork()==0,"global overflow sentinel");expectLimit(() -> b.charge(1));
        }finally{pool.shutdownNow();check(pool.awaitTermination(5,TimeUnit.SECONDS),"executor retained");}
    }
    static void serviceDeadline(){
        // Cross the signed service-clock boundary through real, separately
        // payable search and compilation operations.
        var b=budget(Long.MAX_VALUE);
        b.serviceTicks();
        b.charge(Long.MAX_VALUE/PlanningBudget.WORK_SCALE-4);
        var queue=new AnytimeQueue(b);
        queue.add("work",10L*PlanningBudget.WORK_SCALE,0);
        try(var visit=queue.select().begin()){
            long before=b.serviceTicks();
            for(int i=0;i<10;i++){
                check(!b.yieldRequested(),"early handoff");
                b.compilationCharge(1);
            }
            check(b.serviceTicks()<0&&b.serviceSince(before)==10,"service clock wrap");
            check(b.yieldRequested(),"missing handoff");
        }
        check(!b.yieldRequested(),"expired ticket retained");
    }
    public static void main(String[]args)throws Exception{
        ordinary(0,0);ordinary(Long.MAX_VALUE/16-100_000_000,3);ordinary(10,1);sticky();ordinaryCap();concurrent();serviceDeadline();
        HistoricalBudgetRangeTest.main(args);
        System.out.println("PASS assertions="+assertions+" threaded="+threaded+" weights_unchanged=true sticky_overflow=true wrap_deadline=true");
    }
}
