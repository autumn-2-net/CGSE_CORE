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
        IntegerCountBranch<Key> candidate;
        boolean fired;
        Probe(String mode) {
            stop=mode.startsWith("short")?"bonus":mode.startsWith("long")?"flux":null;
        }
        void hash(String name) {
            if (!fired && name.equals(stop) && candidate != null && candidate.witnessExecutions != null &&
                    candidate.preference == null) {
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
    private static void run(String mode) {
        boolean low=mode.contains("low");
        var probe=new Probe(mode);
        var ore=new Key("ore",probe); var t=new Key("T",probe); var flux=new Key("flux",probe);
        var nickel=new Key("nickel",probe); var silver=new Key("silver",probe); var bonus=new Key("bonus",probe);
        var compiler=new GraphCompiler<>(List.of(
                recipe("prepare",ore,Map.of(flux,1L)),recipe("finish",flux,Map.of(t,1L)),
                recipe("otherA",nickel,Map.of(t,1L)),recipe("otherB",silver,Map.of(t,1L)),
                recipe("direct",ore,Map.of(t,1L,bonus,1L))));
        var stock=Map.of(ore,1L,nickel,1L,silver,1L);
        var b = new PlanningBudget(0, 1_000_000, 1_000_000, 0, (low ? 7L : 16L) << 20,
                () -> false, System::nanoTime);
        GraphPlan<Key> result;
        try (var owner=new IntegerCountSearch<>(compiler,t,1,stock,Map.of(),Set.of(),Set.of(),
                false,true,b,System.nanoTime(),null,false)) {
            boolean reverse = mode.contains("reverse");
            var chain = new String[]{"prepare", "finish"};
            var direct = new String[]{"direct"};
            for (var word : List.of(reverse ? direct : chain, new String[]{"otherA"}, new String[]{"otherB"},
                    reverse ? chain : direct)) {
                long before = b.reservedBytes();
                try (var branch = CountAnytimeTest.proposal(owner, compiler, t, b, word)) {
                    probe.candidate = branch;
                    try { BranchTurns.drive(branch); }
                    finally { probe.candidate = null; }
                    if (branch.plan == null || !branch.plan.status().executable()) throw new AssertionError("unverified alternative");
                    PlanVerifier.verifyRuntimeInventory(branch.plan);
                    owner.collectSettled(List.of(branch));
                }
                if (word[0].startsWith("other") && b.reservedBytes() != before)
                    throw new AssertionError("nonwinning workspace retained");
            }
            while (!owner.step()) {}
            result=owner.result();
        }
        if (b.reservedBytes()!=0 || probe.fired!=(probe.stop!=null)) throw new AssertionError("ownership or missed fault");
        if (result==null || !result.status().executable() || !result.initialExact().equals(Map.of(ore,BigInteger.ONE)) ||
                !result.patternTimesExact().equals(Map.of("direct",BigInteger.ONE)))
            throw new AssertionError("one-step winner not selected");
        PlanVerifier.verify(result);
        PlanVerifier.verifyRuntimeInventory(result);
    }
    public static void main(String[] args) {
        for (var mode:args.length==0?
                "wide low reverse lowreverse short shortreverse long longreverse".split(" "):args)
            run(mode);
    }
}
