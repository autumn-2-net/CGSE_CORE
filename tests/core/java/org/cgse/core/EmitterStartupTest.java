// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** R730. A forced target can borrow startup from an emitter. Compare one
 * necessary startup with a physically funded but removable turnover loop. */
public final class EmitterStartupTest {
    private static final String T = "T", R = "R";
    private static GraphRecipe<String> grow(String id, long in, long out) {
        return new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>(T, in), new GraphRecipe.Slot<>(R, 1L)), Map.of(T, out));
    }
    private static final GraphRecipe<String> growth = grow("gain", 2, 3);
    private static final GraphRecipe<String> fresh = new GraphRecipe<>("fresh", "fresh", List.of(new GraphRecipe.Slot<>(R, 1L)), Map.of(T, 1L));
    private static final GraphRecipe<String> churn = new GraphRecipe<>("again", "again", List.of(new GraphRecipe.Slot<>(T,1L)), Map.of(T,1L));
    private static final List<GraphRecipe<String>> good = List.of(growth);
    private static final List<GraphRecipe<String>> bad = List.of(fresh, churn);
    private static final Map<String,Long> paid = Map.of(R,1L);
    private static GraphPlan<String> prior(boolean cycle) {
        var word = cycle ? new PlanStep.Sequence(List.of(new PlanStep.Batch("fresh",1L), new PlanStep.Batch("again",2L))) : new PlanStep.Batch("gain",1L);
        var recipes = cycle ? Map.of("fresh",fresh,"again",churn) : Map.of("gain",growth);
        var p = new GraphPlan<>(T, 3L, false, word, recipes, Map.of(R,1L,T,2L), Map.of(), Map.of(), GraphPlan.Result.FEASIBLE, 0L, 0L);
        PlanVerifier.verify(p);
        return p;
    }
    private static void inspect(GraphPlan<String> p, boolean turnover, String label, Map<String,Long> stock) {
        if (!p.feasible() && p.missingExact().isEmpty()) return;
        PlanVerifier.verify(p.feasible() ? p : p.fundedForVerification());
        if (p.missingExact().containsKey(T)) throw new AssertionError(label+" billed emitter");
        long runs = p.patternTimesExact().getOrDefault(turnover ? "fresh":"gain", BigInteger.ZERO).longValueExact();
        if (runs < (turnover ? 3L : 1L)) throw new AssertionError(label+" manufactured credit "+p.patternTimesExact());
        long need = Math.max(0, runs - stock.getOrDefault(R,0L));
        if (!p.missingExact().getOrDefault(R, BigInteger.ZERO).equals(BigInteger.valueOf(need)))
            throw new AssertionError(label+" bad bill "+p.missingExact()+" for "+p.patternTimesExact());
        for (var alternative : p.alternatives()) inspect(alternative,turnover,label+" alternative",stock);
    }
    private static void solve(String mode, boolean next, long budget, boolean reuse, boolean turnover,
            GraphMode domain, Map<String,Long> stock, boolean preview) {
        String label = mode+" next="+next+" work="+budget+" preview="+preview;
        boolean full = domain == GraphMode.FULL;
        var b = new PlanningBudget(0, budget, budget, 8192, 32L<<20, ()->false, System::nanoTime, next);
        var w = new GraphPlanningWork<>(new GraphCompiler<>(turnover ? bad:good), T,3L,stock, Set.of(T),Map.of(),false,true,b,domain)
                .missingPreview(preview);
        if (reuse) w.reuseCandidate(prior(turnover));
        try {
            while (!w.step()) {}
            var p = w.result();
            if (!preview && !p.missingExact().isEmpty()) throw new AssertionError("disabled preview " + label);
            inspect(p,turnover,label,stock);
            if (p!=w.limited(new PlanningBudget.Exhausted(PlanningBudget.Limit.SEARCH_LIMIT)))
                throw new AssertionError(label+" unstable");
            if (!full && (p.feasible() || w.originalProofComplete() || p.result()==GraphPlan.Result.INFEASIBLE))
                throw new AssertionError(label+" ACYCLIC traversed excluded source or overclaimed");
            boolean witness = !turnover && stock.getOrDefault(R,0L)>0;
            if (witness && (w.originalProofComplete() || p.result()==GraphPlan.Result.INFEASIBLE))
                throw new AssertionError(label+" false impossibility");
            if (!witness && p.feasible()) throw new AssertionError(label+" false feasible");
            if ((reuse ? budget>=128L : budget>=1_000_000L) && full && witness && !p.feasible())
                throw new AssertionError(label+" missed 2T+R -> 3T");
            if (budget>=1_000_000L && full && preview && !witness && !turnover &&
                    !Map.of(R,BigInteger.ONE).equals(p.missingExact()))
                throw new AssertionError(label+" expected one raw by 2T+R -> 3T, actual "+p.missingExact());
        } finally {
            w.close();
            if (b.reservedBytes()!=0) throw new AssertionError(label+" leak="+b.reservedBytes());
        }
    }
    public static void main(String[] args) {
        for (var mode : args.length == 0 ? "fresh warm gap short cut churn stocked".split(" ") : args) {
            boolean limited = mode.equals("short");
            for (boolean next : new boolean[]{true,false})
                for (boolean preview : new boolean[]{true,false})
                    for (long budget : limited ? new long[]{16,128,512,1024,2048,8192,16384,32768} : new long[]{1_000_000}) {
                        solve(mode, next, budget, mode.equals("warm") || limited || mode.equals("churn"),mode.equals("churn"),
                                mode.equals("cut") ? GraphMode.ACYCLIC : GraphMode.FULL,
                                mode.equals("gap") ? Map.of() : mode.equals("stocked") ? Map.of(T,3L,R,1L):paid, preview);
                    }
        }
    }
}
