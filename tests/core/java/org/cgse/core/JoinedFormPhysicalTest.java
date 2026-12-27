// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.util.*;
import java.math.BigInteger;

public final class JoinedFormPhysicalTest {
    static GraphRecipe.Slot<String> port(String key, long n) { return new GraphRecipe.Slot<>(key, n); }
    @SafeVarargs
    static GraphRecipe<String> step(String id, Map<String, Long> outputs, GraphRecipe.Slot<String>... inputs) {
        return new GraphRecipe<>(id, id, List.of(inputs), outputs);
    }
    static PlanningBudget account() {
        return new PlanningBudget(0, 1_000_000, 1_000_000, 8192, 32L<<20, () -> false, System::nanoTime, true);
    }

    static void check(String mode, boolean reverse, boolean ready) {
        var make = step("make", Map.of("T",1L), port("A",1));
        var move = switch (mode) {
            case "raw" -> step("move", Map.of("B",1L), port("A",1),port("X",1));
            case "multi" -> step("move", Map.of("B",1L), port("A",2),port("X",1));
            case "same" -> step("move", Map.of("B",1L,"A",1L), port("A",2));
            case "self" -> step("move", Map.of("B",2L), port("A",1),port("B",1));
            case "mixed" -> step("move", Map.of("B",1L), port("A",1),new GraphRecipe.Slot<>("X",1,1,true,false));
            case "charge" -> step("move", Map.of("B",1L),new GraphRecipe.Slot<>("A",1,0,true,false));
            case "twin" -> step("move", Map.of("B",1L,"C",1L), port("A",1));
            case "slag" -> step("move", Map.of("B",1L,"slag",1L), port("A",1));
            default -> step("move", Map.of("B",1L), port("A",1));
        };
        var grow = mode.equals("twin") ? step("join", Map.of("A",3L), port("B",2),port("C",2))
                : step("join", Map.of("A",mode.equals("multi") ? 5L:3L),port("B",2));
        var recipes = new ArrayList<>(List.of(make, move, grow));
        if (mode.equals("free")) recipes.add(step("free", Map.of("B",1L), port("X", 1)));
        if (mode.equals("zero")) recipes.add(step("free", Map.of("A",1L), port("X", 1)));
        if (reverse) Collections.reverse(recipes);
        var b = account();
        boolean bad = false;
        int lot = mode.equals("multi") ? 4 : mode.equals("same") ? 3 : mode.equals("self") ? 1 : 2;
        boolean hasExit = mode.equals("charge") || mode.equals("free") || mode.equals("zero");
        var stock = Map.of("A", ready ? lot+1L : lot+0L, "X", 3L,"B",mode.equals("self")?1L:0L);
        var c = new GraphCompiler<>(recipes);
        try (var g = new SeedStartupGuard<>(c.verificationCatalog(), SequenceSummary.recipe(make), stock, Map.of(), Set.of(), "T", 1, b)) {
            while (!g.step()) {}
            bad = g.lost().isEmpty() != (ready||hasExit);
            System.out.println(mode + " " + reverse + " " + ready + " " + g.lost() + " nodes=" + b.nodes());
        }
        if (b.reservedBytes() != 0) throw new AssertionError("leak");
        if (bad) throw new AssertionError(mode+" skipped replenishment or false depletion "+ready);
    }
    static void wide() {
        var entries = new ArrayList<CapturedCatalog.Entry<String>>();
        var sources = new LinkedHashMap<String,List<Integer>>();
        var ports = new ArrayList<CapturedRecipe.Input<String>>();
        BigInteger m = BigInteger.ONE.shiftLeft(59);
        for (int i=0; i<40; i++) {
            String label = "form"+i;
            m = m.nextProbablePrime();
            sources.put(label, List.of(entries.size()));
            entries.add(new CapturedCatalog.Entry<>(label,label,new CapturedRecipe<>(List.of(input("A",1)),List.of(
                    new CapturedRecipe.Amount<>(label,m.longValueExact())),true,false)));
            ports.add(input(label,m.longValueExact()-1));
        }
        sources.put("A",List.of(entries.size()));
        entries.add(new CapturedCatalog.Entry<>("join","join",new CapturedRecipe<>(ports,List.of(
                new CapturedRecipe.Amount<>("A",41)),true,false)));
        var make = step("make",Map.of("T",1L),port("A",1));
        var witness = new GraphPlan<>("T",1,true,new PlanStep.Batch("make",1),Map.of("make",make), Map.of("A",1L),
            Map.of(),Map.of(),GraphPlan.Result.FEASIBLE,0,0);
        var b=account();
        try (var g=new CapturedStartupVerification<>(entries,sources,witness,Map.of("A",2L),Set.of(),b,false)) {
            while (!g.step()) {}
            System.out.println("wide "+g.reason()+" accepted="+g.accepted());
            if (g.accepted()) throw new AssertionError("one token cannot replenish forty forms");
        }
        if (b.reservedBytes()!=0) throw new AssertionError("leak");
    }
    static CapturedRecipe.Input<String> input(String key, long n) {
        return new CapturedRecipe.Input<>(1, List.of(new CapturedRecipe.Candidate<>(
                new CapturedRecipe.Amount<>(key,n),null,false),
                new CapturedRecipe.Candidate<>(new CapturedRecipe.Amount<>(key,n+1),null,false)));
    }
    public static void main(String[] args) {
        for (String mode : args.length==0 ? "raw slag twin charge multi same self zero free mixed wide".split(" ") : args)
            if (mode.equals("wide")) wide();
            else for (boolean reverse : new boolean[]{false,true}) for (boolean ready : new boolean[]{true,false}) check(mode,reverse,ready);
    }
}
