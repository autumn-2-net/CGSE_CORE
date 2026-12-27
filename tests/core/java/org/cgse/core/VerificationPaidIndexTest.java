// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** Same recipe IDs are not a cache key. Prefixes, goals and outputs are rechecked. */
public final class VerificationPaidIndexTest {
    private static final int N = 512;
    private static final BigInteger B = BigInteger.valueOf(N);
    private static PlanningBudget budget(long work) {
        return new PlanningBudget(0,work,2_000_000,8192,64L<<20,() -> false,System::nanoTime,true);
    }
    private static PlanStep word(int runs,boolean reverse) {
        var steps = new ArrayList<PlanStep>();
        for (int i=0;i<runs;i++) {
            steps.add(new PlanStep.Batch(reverse && i==0 ? "b" : "a",1));
            steps.add(new PlanStep.Batch(reverse && i==0 ? "a" : "b",1));
        }
        return new PlanStep.Sequence(steps);
    }
    private static Map<String,GraphRecipe<String>> recipes(int output) {
        return Map.of("a",new GraphRecipe<>("a","a",List.of(new GraphRecipe.Slot<>("ore",1)),Map.of("mid",1L)),
                "b",new GraphRecipe<>("b","b",List.of(new GraphRecipe.Slot<>("mid",1)),Map.of("out",(long)output)));
    }
    private static GraphPlan<String> plan(PlanStep word, BigInteger count) {
        return new GraphPlan<>("out",N,false,word,recipes(1),Map.of("ore",count),Map.of(),Map.of(),
                GraphPlan.Result.FEASIBLE,0,0);
    }
    private static long check(GraphPlan<String> plan, BigInteger runs, int rate, long limit, boolean floor) {
        var b = budget(limit);
        try (var replay = floor ? PlanVerification.refillAfterWork(plan,b,Long.MAX_VALUE) : new PlanVerification<>(plan,b)) {
            while (!replay.step()) {}
            if (!replay.patternCounts().equals(Map.of("a",runs,"b",runs)) ||
                    !List.copyOf(replay.patternCounts().keySet()).equals(List.of("a","b")) ||
                    !replay.physicalProduced("mid").equals(runs) ||
                    !replay.physicalProduced("out").equals(runs.multiply(BigInteger.valueOf(rate))) ||
                    !replay.summary().delta("out").equals(runs.multiply(BigInteger.valueOf(rate))))
                throw new AssertionError("gross count, binding or order error");
            return b.nodes();
        } finally {
            if (b.reservedBytes()!=0) throw new AssertionError("verification leaked");
        }
    }
    private static void probe(String mode) {
        var p = plan(word(N, mode.equals("order")), mode.equals("stock") ? B.subtract(BigInteger.ONE) : B);
        if (mode.equals("stock") || mode.equals("order")) {
            p.patternTimesExact();
            try {
                check(p,B,1,2_000_000,false);
                throw new AssertionError("invalid prefix accepted");
            } catch (IllegalArgumentException ex) {
                if (!ex.getMessage().startsWith("Unfunded prefix")) throw ex;
            }
            return;
        }
        if (mode.equals("foreignCount")) {
            var wrong = new PlanCountComputation(word(N+1,false));
            while (!wrong.step(null)) {}
            p.retainCounts(wrong);
            if (p.knownPatternTimes()!=null) throw new AssertionError("foreign word counts imported");
            check(p,B,1,2_000_000,false);
            return;
        }
        if (mode.equals("foreignFold") || mode.equals("foreignBinding") || mode.equals("fold")) {
            var word = mode.equals("foreignFold") ? word(N+1,false) : p.steps();
            var bindings = mode.equals("foreignBinding") ? recipes(2) : p.recipes();
            var b = budget(2_000_000);
            try (var fold = new SummaryComputation<>(word,bindings,b,true)) {
                while (!fold.step()) {}
                p.retainBatches(fold);
            }
            if (b.reservedBytes()!=0) throw new AssertionError("fold leaked");
            if (mode.equals("fold") != (p.knownPatternTimes()!=null) ||
                    mode.equals("fold") != (p.executionShape()!=null)) throw new AssertionError("wrong fold scope");
            check(p,B,1,2_000_000,false);
            return;
        }
        if (mode.equals("rebinding")) {
            var paid=p.patternTimesExact();
            var changed=GraphPlan.ownedRefill(p,p.steps(),recipes(2),p.initialExact(),Map.of(),GraphPlan.Result.FEASIBLE,0);
            if (changed.knownPatternTimes()!=paid || changed.executionShape()!=null) throw new AssertionError("binding scope");
            check(changed,B,2,2_000_000,false);
            return;
        }
        if (mode.equals("nested")) {
            var total=BigInteger.valueOf(Long.MAX_VALUE).shiftLeft(1);
            var q=plan(new PlanStep.Repeat(new PlanStep.Repeat(word(1,false),Long.MAX_VALUE),2),total);
            q.patternTimesExact();
            check(q,total,1,2_000_000,false);
            return;
        }
        long cold=check(plan(p.steps(),B),B,1,2_000_000,false);
        p.patternTimesExact();
        boolean floor=mode.equals("floor");
        long warm=check(p,B,1,mode.equals("cut") ? cold-1 : 2_000_000,floor);
        System.out.println(mode+" cold="+cold+" warm="+warm);
        if (floor ? warm!=cold : warm>=cold) throw new AssertionError("unnecessary recount or cost floor changed");
    }
    public static void main(String[] args) {
        if (args.length==0) args=new String[]{"cost","cut","fold","foreignCount","foreignFold","foreignBinding","rebinding","stock","order","nested","floor"};
        for (var id : args) probe(id);
    }
}
