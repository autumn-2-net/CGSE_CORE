// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;

/** An externally supplied port may also be a producible co-product. The
 * same compiler is deliberately shared between orders of different scopes. */
public final class EmittedProducerTest {
    private static GraphRecipe<String> row(String id, Map<String, Long> in, Map<String, Long> out) {
        var slots = new ArrayList<GraphRecipe.Slot<String>>();
        in.forEach((k, n) -> slots.add(new GraphRecipe.Slot<>(k, n, slots.size())));
        return new GraphRecipe<>(id, id, slots, out);
    }

    private static GraphPlan<String> plan(GraphCompiler<String> compiler, Set<String> supply, String target,
                                           Map<String, Long> stock, Map<String, Long> seeds, boolean force,
                                           boolean next, GraphMode mode, long kib, boolean preview) {
        var budget = new PlanningBudget(0, 1_000_000, 1_000_000, 8192, kib << 10,
                () -> false, System::nanoTime, next);
        var work = new GraphPlanningWork<>(compiler, target, 1, stock, supply, seeds, false, force,
                budget, mode).missingPreview(preview);
        try {
            while (!work.step()) {}
            var p = work.result();
            if (p.feasible()) {
                if (!p.missing().isEmpty() || work.originalProofComplete())
                    throw new AssertionError("Conflicting conclusions");
                PlanVerifier.verify(p);
            }
            return p;
        } finally {
            work.close();
            if (budget.reservedBytes() != 0 || compiler.cacheMetrics().activeSearches()!=0)
                throw new AssertionError("Leaked scope");
        }
    }

    private static void chain(boolean next, GraphMode mode, boolean reverse) {
        for (int n : new int[]{2, 145}) {
            var rules = new ArrayList<GraphRecipe<String>>();
            for (int i = 1; i <= n; i++)
                rules.add(row("r"+i, Map.of("g"+(i-1), 1L), Map.of("g"+i, 1L)));
            if (reverse) Collections.reverse(rules);
            var compiler = new GraphCompiler<>(rules);
            var source = "g" + (n-1);
            var forced = "g" + n;
            for (boolean preview : new boolean[]{true, false}) {
                for (long kib : n == 2 ? new long[]{128, 65_536} : new long[]{65_536}) {
                    var p = plan(compiler, Set.of(source), forced, Map.of(), Map.of(), true, next, mode, kib, preview);
                    if (!p.feasible() || !p.initial().equals(Map.of(source, 1L)) ||
                            !p.patternTimes().equals(Map.of("r"+n,1L)))
                        throw new AssertionError("External key expanded, n="+n+" mode="+mode+" next="+next+
                                " kib="+kib+" "+p.result()+" "+p.missing());
                }
                var original = plan(compiler, Set.of(), forced, Map.of("g0",1L), Map.of(),
                        true, next, mode, 65_536, preview);
                if (!original.feasible() || original.patternTimes().size()!=n ||
                        !original.initial().equals(Map.of("g0",1L)))
                    throw new AssertionError("External or stale branch leaked into regular order");
            }
        }
    }

    private static void coproduced(boolean next, GraphMode mode, boolean reverse) {
        var rules = new ArrayList<>(List.of(
                row("pair", Map.of("feed", 1L), Map.of("gas",2L,"pipe",1L)),
                row("finish", Map.of("pipe", 1L,"gas",100L), Map.of("T",1L))));
        if (reverse) Collections.reverse(rules);
        var compiler = new GraphCompiler<>(rules);
        for (boolean emit : new boolean[]{true, false, true}) {
            var supplied = emit ? Set.of("gas") : Set.<String>of();
            long n = emit ? 1 : 50;
            var p = plan(compiler,supplied,"T",Map.of("feed",n),Map.of(),true,next,mode,128,true);
            if (!p.feasible() || !p.patternTimes().equals(Map.of("pair",n,"finish",1L)) ||
                    p.initial().getOrDefault("gas",0L)!=(emit?98L:0L))
                throw new AssertionError("Co-product: "+emit+" "+mode+" "+next+" "+p.result()+
                        " initial="+p.initial()+" missing="+p.missing()+" counts="+p.patternTimes());
        }
        var force = plan(compiler, Set.of("gas"), "gas", Map.of("feed", 1L), Map.of(),
                true, next, mode, 65_536, true);
        if (!force.feasible() || !force.patternTimes().equals(Map.of("pair",1L)))
            throw new AssertionError("Forced production incorrectly elided "+force.result()+" "+force.patternTimes());
    }

    private static void cyclic(boolean next, GraphMode mode) {
        var compiler = new GraphCompiler<>(List.of(
                row("in", Map.of("gas", 2L), Map.of("M", 1L)),
                row("back", Map.of("M",1L, "ore",1L), Map.of("gas", 4L)),
                row("finish", Map.of("M",1L), Map.of("T",1L))));
        var p = plan(compiler, Set.of("gas"), "T", Map.of(), Map.of("gas",3L), true, next, mode, 65_536, true);
        if (!p.feasible() || !p.patternTimes().equals(Map.of("in",1L,"finish",1L)) ||
                !p.initial().equals(Map.of("gas",5L)))
            throw new AssertionError("Emission cycle or explicit seed "+mode+" "+next+" "+p.result()+" "+p.initial()+" "+p.missing());
    }

    public static void main(String[] args) {
        for (String kind : args.length == 0 ? new String[]{"chain", "co", "cycle"} : args)
            for (boolean next : new boolean[]{true, false}) for (var mode : GraphMode.values()) {
                if (kind.equals("cycle")) cyclic(next,mode);
                for (boolean reverse : new boolean[]{false, true}) {
                    if (kind.equals("chain")) chain(next,mode,reverse);
                    if (kind.equals("co")) coproduced(next,mode,reverse);
                }
            }
    }
}
