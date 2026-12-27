// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** Compare four paid count proposals. The middle two spend different raw
 * materials and cannot beat the incumbent. Retaining their workspaces can
 * starve the final one-step plan even though its bill matches the incumbent. */
public final class CountSingleWinnerTest {
    private static final class PriceFailure extends RuntimeException {}
    private static final class Probe {
        final String stop;
        int pareto;
        boolean fired;
        Probe(String mode) {
            stop=mode.startsWith("short")?"bonus":mode.startsWith("long")?"flux":null;
        }
        void hash(String name) {
            boolean owner=false, dominance=false, charge=false;
            for (var frame:Thread.currentThread().getStackTrace()) {
                if (frame.getClassName().equals(IntegerCountSearch.class.getName()))
                    owner |= frame.getMethodName().equals("retain");
                if (frame.getClassName().equals(PlanPreference.class.getName())) {
                    dominance |= frame.getMethodName().equals("dominates");
                    charge |= frame.getMethodName().equals("of");
                }
            }
            if (owner && dominance) pareto++;
            if (!fired && charge && name.equals(stop)) {
                fired=true;
                throw new PriceFailure();
            }
        }
    }
    private record Key(String name,Probe probe) {
        @Override public int hashCode() { probe.hash(name); return name.hashCode(); }
    }
    private static GraphRecipe<Key> recipe(String id,Key input,Map<Key,Long> outputs) {
        return new GraphRecipe<>(id,id,List.of(new GraphRecipe.Slot<>(input,1)),outputs);
    }
    private static void give(IntegerCountBranch<Key> branch,String... word) {
        var ids=List.of(word);
        var counts=branch.model.recipes.stream().map(r->ids.contains(r.id())?BigInteger.ONE:BigInteger.ZERO)
                .toArray(BigInteger[]::new);
        if (!Arrays.stream(counts).reduce(BigInteger.ZERO,BigInteger::add).equals(BigInteger.valueOf(word.length)))
            throw new AssertionError("missing binding");
        List<PlanStep> steps=new ArrayList<>();
        for (var id:ids) steps.add(new PlanStep.Batch(id,1));
        branch.compiledCandidate(counts,steps.size()==1?steps.get(0):new PlanStep.Sequence(steps));
    }
    private static void run(String mode) throws Exception {
        boolean low=mode.contains("low");
        var probe=new Probe(mode);
        var ore=new Key("ore",probe); var t=new Key("T",probe); var flux=new Key("flux",probe);
        var nickel=new Key("nickel",probe); var silver=new Key("silver",probe); var bonus=new Key("bonus",probe);
        var compiler=new GraphCompiler<>(List.of(
                recipe("prepare",ore,Map.of(flux,1L)),recipe("finish",flux,Map.of(t,1L)),
                recipe("otherA",nickel,Map.of(t,1L)),recipe("otherB",silver,Map.of(t,1L)),
                recipe("direct",ore,Map.of(t,1L,bonus,1L))));
        var stock=Map.of(ore,1L,nickel,1L,silver,1L);
        var b=new PlanningBudget(0,1_000_000,1_000_000,0,(low?7L:16L)<<20,()->false,System::nanoTime,
                !mode.endsWith("old"));
        GraphPlan<Key> result;
        try (var owner=new IntegerCountSearch<>(compiler,t,1,stock,Map.of(),Set.of(),Set.of(),
                false,true,b,System.nanoTime(),null,false)) {
            var field=IntegerCountSearch.class.getDeclaredField("pending");
            field.setAccessible(true);
            @SuppressWarnings("unchecked") var candidates=(Deque<IntegerCountBranch<Key>>)field.get(owner);
            var root=candidates.getFirst();
            boolean reverse=mode.contains("reverse");
            if (reverse) give(root,"direct"); else give(root,"prepare","finish");
            for (int i=0;i<3;i++) {
                var branch=new IntegerCountBranch<>(root.model,root.execution,t,1,stock,Map.of(),Set.of(),
                        false,true,b,System.nanoTime(),List.of());
                if (i==0) give(branch,"otherA");
                else if (i==1) give(branch,"otherB");
                else if (reverse) give(branch,"prepare","finish");
                else give(branch,"direct");
                candidates.addLast(branch);
            }
            while (!owner.step()) {}
            result=owner.result();
        }
        boolean archive=Arrays.stream(IntegerCountSearch.class.getDeclaredFields()).anyMatch(f->f.getName().equals("frontier"));
        if (b.reservedBytes()!=0 || probe.fired!=(probe.stop!=null)) throw new AssertionError("ownership or missed fault");
        if (result==null || !result.feasible() || !result.initialExact().equals(Map.of(ore,BigInteger.ONE)) ||
                !result.patternTimesExact().equals(Map.of("direct",BigInteger.ONE)))
            throw new AssertionError("one-step winner not selected");
        PlanVerifier.verify(result);
        if (mode.equals("shape") && (archive || probe.pareto!=0))
            throw new AssertionError("only the winner must be retained");
    }
    public static void main(String[] args) throws Exception {
        for (var mode:args.length==0?
                "wide wideold low lowold short shortold longreverse longreverseold shape".split(" "):args)
            run(mode);
    }
}
