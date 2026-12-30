// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;

/** Label refresh cannot erase the prior completed source or the committed cycle view. */
public final class RefillDisplayRetentionTest {
    static PlanningBudget budget() {
        return new PlanningBudget(0,1_000_000,1_000_000,8192,64L<<20,()->false,System::nanoTime);
    }

    static GraphRecipe<String> recipe(String id,String left,String right) {
        return new GraphRecipe<>(id,id,List.of(new GraphRecipe.Slot<>(left,1),new GraphRecipe.Slot<>(right,1)),Map.of("T",1L));
    }
    static GraphPlan<String> bill(GraphRecipe<String> row) {
        var p = new GraphPlan<>("T",1,false,new PlanStep.Batch(row.id(),1),Map.of(row.id(),row),
                row.inputs(),Map.of(),row.inputs(),GraphPlan.Result.MISSING_INPUT,0,0);
        PlanVerifier.verify(p.fundedForVerification());
        return p;
    }
    static int known(GraphPlan<String> p) {
        int labels=0;
        for (var key : p.missingExact().keySet()) {
            var label=p.missingBoundary(key).source();
            if (label==GraphPlan.MissingSource.TERMINAL_UNDER_CURRENT_COVERAGE) labels++;
            else if (label!=GraphPlan.MissingSource.UNASSESSED) throw new AssertionError("invented source "+label);
        }
        return labels;
    }
    private record Labels(int primary, int second) {}

    // Find the memory boundaries by observation. A refreshed view
    // cannot replace a complete prior assessment by a partial one.
    private static Labels measure(GraphPlan<String> input, RefillProducerOrder<String> order,
            GraphCompiler<String> compiler, PlanningBudget b, long available, boolean refresh) {
        long held = b.availableBytes() - available;
        b.reserve(held);
        try (var pending = new RefillBoundaryDiagnostics.Pending<>(compiler, order, b);
                var operation = refresh ? pending.select(input) : new RefillBoundaryDiagnostics<>(input, compiler, order, b)) {
            while (!operation.step()) {}
            var answer = operation.result();
            var alt = answer.alternatives().get(0);
            if (!answer.missing().equals(input.missing()) ||
                    !alt.missing().equals(input.alternatives().get(0).missing()))
                throw new AssertionError("lost a choice");
            PlanVerifier.verify(answer.fundedForVerification());
            PlanVerifier.verify(alt.fundedForVerification());
            return new Labels(known(answer), known(alt));
        } finally { b.release(held); }
    }

    private static void labels() {
        var b = budget();
        var a = recipe("primary", "A", "B");
        var c = recipe("option", "C", "D");
        var compiler = new GraphCompiler<>(List.of(a, c));
        var both = bill(a).withAlternatives(List.of(bill(c)));
        try (var order = new RefillProducerOrder<>(compiler, List.of("A","B","C","D"), Set.of(), Set.of(), b)) {
            while (!order.step()) {}
            GraphPlan<String> paid;
            try (var first = new RefillBoundaryDiagnostics<>(both, compiler, order, b)) {
                while (!first.step()) {}
                paid = first.result();
            }
            if (known(paid) != 2 || known(paid.alternatives().get(0)) != 2) throw new AssertionError("unpaid fixture");
            var done = new Labels(2, 2);
            var observed = new HashSet<Labels>();
            long peak = Math.min(b.availableBytes(), b.peakBytes());
            for (long room = 0; room <= peak; room++) {
                var fresh = measure(both, order, compiler, b, room, false);
                if (!observed.add(fresh)) continue;
                if (!done.equals(measure(paid, order, compiler, b, room, true)) ||
                        room > 0 && !done.equals(measure(paid, order, compiler, b, room - 1, true)))
                    throw new AssertionError("diagnostic refresh lost evidence at " + fresh);
                if (fresh.equals(done)) break;
            }
            if (!observed.containsAll(List.of(new Labels(0, 0), new Labels(1, 0), new Labels(2, 0), done)))
                throw new AssertionError(observed);
        } finally {
            if (b.reservedBytes() != 0) throw new AssertionError("diagnostic leak");
        }
    }

    private static void cycles() {
        var probes = new TreeSet<Long>();
        var full = view(0, probes);
        boolean published = false;
        for (long visit : probes) {
            var cut = view(visit, null);
            if (!cut.refillCycles().isEmpty()) {
                if (!cut.missing().equals(full.missing()) || !cut.refillCycles().equals(full.refillCycles()))
                    throw new AssertionError("changed a paid cycle");
                published = true;
            } else if (published) throw new AssertionError("lost an earlier cycle annotation");
        }
        if (!published) throw new AssertionError("no intermediate cycle view");
    }

    private static GraphPlan<String> view(long visit, Set<Long> probes) {
        var b = budget();
        var make=new GraphRecipe<>("make","make",List.of(new GraphRecipe.Slot<>("A",1),new GraphRecipe.Slot<>("feed",1)),Map.of("B",1L));
        var back=new GraphRecipe<>("return","return",List.of(new GraphRecipe.Slot<>("B",1)),Map.of("A",2L));
        var finish=new GraphRecipe<>("finish","finish",List.of(new GraphRecipe.Slot<>("A",10)),Map.of("G",1L));
        var fuel=new GraphRecipe<>("fuel","fuel",List.of(new GraphRecipe.Slot<>("ore",1)),Map.of("feed",2L));
        var compiler=new GraphCompiler<>(List.of(make,back,finish,fuel));
        var work=new CatalystPlanningWork<String>(CatalystPolicy.STOCK,b,policy ->
                new GraphPlanningWork<>(compiler,"G",1,Map.of(),false,true,b).catalysts(policy));
        try {
            boolean done;
            while (!(done = work.step())) {
                long n = b.refillDiagnosticWork();
                if (n == 0) continue;
                if (probes != null) probes.add(n);
                if (visit == n) break;
            }
            long charged = b.nodes();
            var answer = done ? work.result() : work.limited(new PlanningBudget.Exhausted(PlanningBudget.Limit.SEARCH_LIMIT));
            if (charged != b.nodes() || answer != work.result() || answer != work.latest().plan())
                throw new AssertionError("unpaid or stale diagnostic view");
            if ((done && (visit > 0 || answer.refillCycles().isEmpty())) || answer.alternatives().isEmpty())
                throw new AssertionError("lost paid cycle view " + visit + "/" + b.refillDiagnosticWork());
            PlanVerifier.verify(answer.fundedForVerification());
            for (var option : answer.alternatives()) PlanVerifier.verify(option.fundedForVerification());
            return answer;
        } finally {
            work.close();
            if (b.reservedBytes()!=0) throw new AssertionError("cycle display leak");
        }
    }

    public static void main(String[] args) {
        labels();
        cycles();
    }
}
