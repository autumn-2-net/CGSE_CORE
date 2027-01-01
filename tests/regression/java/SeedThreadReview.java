package org.cgse.core;

import java.util.*;
import java.util.concurrent.*;
import static org.cgse.core.GeneralSearchReview.*;

public class SeedThreadReview {
    public static void main(String[] args) throws Exception {
        for (int width : new int[]{1,4,8,16}) {
            run(width, false);
            run(width, true);
        }
    }

    static long amount(int id) {
        return id % 2 == 0 ? Long.MAX_VALUE : 123456789L;
    }

    static void run(int width, boolean selfReturn) throws Exception {
        var jobs = new ArrayList<CompletableFuture<GraphPlan<String>>>();
        var budgets = new ArrayList<PlanningBudget>();
        var threads = ConcurrentHashMap.<String>newKeySet();
        int proven = 0;
        try (var scheduler = new PlanningScheduler(width,32,1,1_000_000)) {
            for (int id = 0; id < 12; id++) {
                var b = budget();
                budgets.add(b);
                var opt = SeedOracleReview.longSearch(amount(id), selfReturn, b);
                jobs.add(scheduler.submit(new PlanningScheduler.Work<GraphPlan<String>>() {
                    public boolean advance(PlanningScheduler.Slice slice) {
                        threads.add(Thread.currentThread().getName());
                        while (slice.nextUncharged()) if (opt.step()) return true;
                        return false;
                    }
                    public GraphPlan<String> result() {
                        var got = opt.result();
                        var proof = got.seedOptimality();
                        check(proof != null && proof.cardinalityProven() == opt.cardinalityProven()
                                && proof.quantitiesParetoProven() == opt.amountsProven(), "lost thread migration proof");
                        return got;
                    }
                    public void close() { opt.close(); }
                }, b));
            }
            for (int id = 0; id < jobs.size(); id++) {
                var p = jobs.get(id).get(15,TimeUnit.SECONDS);
                SeedOracleReview.checkLong(p, amount(id), selfReturn, true);
                if (p.seedOptimality().cardinalityProven()) proven++;
            }
        }
        for (var b : budgets) check(b.reservedBytes()==0, "thread seed memory");
        System.out.println("SEED THREAD workers="+width+" orders=12 used_threads="+threads.size()
                +" selfReturn="+selfReturn+" proven="+proven+" unresolved="+(jobs.size()-proven));
    }
}
