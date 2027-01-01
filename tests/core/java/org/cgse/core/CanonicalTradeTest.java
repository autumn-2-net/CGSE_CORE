// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;

/** A cheaper single-key leader need not dominate a different stock trade. */
public final class CanonicalTradeTest {
    private static final List<GraphRecipe<String>> CATALOG = List.of(
            new GraphRecipe<>("make","make",List.of(new GraphRecipe.Slot<>("A",1),
                    new GraphRecipe.Slot<>("feed",1)),Map.of("B",1L)),
            new GraphRecipe<>("return","return",List.of(new GraphRecipe.Slot<>("B",1)),Map.of("A",2L)),
            new GraphRecipe<>("finish","finish",List.of(new GraphRecipe.Slot<>("A",10)),Map.of("G",1L)),
            new GraphRecipe<>("fuel","fuel",List.of(new GraphRecipe.Slot<>("ore",1)),Map.of("feed",2L)));
    private static final Map<String,Long> A10=Map.of("A",10L), B5=Map.of("B",5L);


    private static final Map<String, Long> STOCK=Map.of("Y",1L);
    private static GraphRecipe<String> cheap(long cost) {
        return new GraphRecipe<>("shortcut","shortcut",List.of(new GraphRecipe.Slot<>("B",cost),
                new GraphRecipe.Slot<>("Y",1L)),Map.of("G",1L));
    }

    private static boolean check(GraphPlan<String> p, GraphCompiler<String> c, Set<String> excluded) {
        var b=new PlanningBudget(0,100_000,8L<<20,()->false,System::nanoTime);
        var v=new RefillWitnessCheck<>(c,STOCK,Set.of(),Map.of(),excluded,true,b);
        try {
            while(!v.reprice(p)) {}
            return v.accepted() && v.netProduction(p);
        } finally {v.reset();if(b.reservedBytes()!=0) throw new AssertionError("check leak");}
    }

    private static List<GraphPlan<String>> rows(GraphPlan<String> root) {
        var out=new ArrayList<GraphPlan<String>>();out.add(root);out.addAll(root.alternatives());return out;
    }

    private static PlanningBudget budget() {
        return new PlanningBudget(0,1_000_000,16L<<20,()->false,System::nanoTime);
    }

    private static GraphPlan<String> canonical(GraphCompiler<String> compiler) {
        var b=budget();
        GraphPlan<String> result;
        try(var fresh=CountPayments.fromRequest(compiler,"G",1,STOCK,
                Set.of(),Map.of(),Set.of(),false,true,b).deferDiagnostics()) {
            while(!fresh.step()) {}
            result = fresh.result();
        }
        if(b.reservedBytes()!=0) throw new AssertionError("fresh leak");
        return result;
    }

    private static void run(String mode) {
        var shortcut=cheap(mode.startsWith("tie")?5:mode.startsWith("worse")?6:4);
        var catalog=new ArrayList<>(CATALOG);
        if(mode.startsWith("reverse"))catalog.add(0,shortcut);else catalog.add(shortcut);
        var c=new GraphCompiler<>(catalog);
        var incumbent=new GraphPlan<>("G",1,false,new PlanStep.Batch("shortcut",1),Map.of("shortcut",shortcut),
                shortcut.inputs(),Map.<String,Long>of(),Map.of("B",shortcut.inputs().get("B")),PlanningStatus.refill(false),0,0);
        var fresh=canonical(c);
        var union=rows(fresh); union.add(incumbent);
        for(var p:union) {
            PlanVerifier.verify(p.fundedForVerification());
            if(!check(p,c,Set.of())) throw new AssertionError("invalid reference "+p.missing());
            p.markNetProductionVerified();
        }
        var b=budget(); GraphPlan<String> result;
        try(var search=new CountPayments<>(c,incumbent,STOCK,Set.of(),Set.of(),true,false,b)) {
            search.retainUnchanged(false);
            while (!search.step()) {
                if (rows(search.result()).stream().noneMatch(p -> SeedPortfolio.dominates(p, incumbent)))
                    throw new AssertionError("Paused merge discarded the incumbent " + mode);
            }
            result=search.result();
        }
        if(b.reservedBytes()!=0)throw new AssertionError("union leak");
        for(var p:rows(result)) {
            PlanVerifier.verify(p.fundedForVerification());
            if(!check(p,c,Set.of())) throw new AssertionError("invalid final");
        }
        for(var p:union) if(rows(result).stream().noneMatch(q->SeedPortfolio.dominates(q,p)))
            throw new AssertionError("lost verified incomparable bill "+p.initial());
    }

    private static void bindings(String mode, boolean reverse) {
        var shortRoute=cheap(4);
        var oldRows=new ArrayList<>(CATALOG);oldRows.add(shortRoute);
        var source=new GraphCompiler<>(oldRows);
        var destination=new ArrayList<>(CATALOG);
        boolean alias=mode.startsWith("alias"), gone=mode.startsWith("gone"), denied=mode.startsWith("deny");
        if(!gone) destination.add(alias?cheap(6):shortRoute);
        var c=new GraphCompiler<>(destination);
        Set<String> excluded=denied?Set.of("shortcut"):Set.of();
        PlanStep finish=new PlanStep.Batch("finish",1);
        var ring=new PlanStep.Sequence(List.of(new PlanStep.Batch("return",5),finish));
        var first=new GraphPlan<>("G",1,false,ring,Map.of("return",CATALOG.get(1),"finish",CATALOG.get(2)),
                B5,Map.of(),B5,PlanningStatus.refill(true),0,0);
        var other=new GraphPlan<>("G",1,false,new PlanStep.Batch("shortcut",1),Map.of("shortcut",shortRoute),
                shortRoute.inputs(),Map.of(),Map.of("B",4L),PlanningStatus.refill(false),0,0);
        for(var p:List.of(first,other)) {
            PlanVerifier.verify(p.fundedForVerification());
            if(!check(p,source,Set.of())) throw new AssertionError("bad source");
            p.markNetProductionVerified();
        }
        if(SeedPortfolio.dominates(other,first) || SeedPortfolio.dominates(first,other))
            throw new AssertionError("not a real material trade");
        if(!check(first,c,excluded) || check(other,c,excluded)==(alias||denied||gone))
            throw new AssertionError("scope control");
        var archive = reverse ? other.withAlternatives(List.of(first)) : first.withAlternatives(List.of(other));

        var b=budget();
        try(var search=new CountPayments<>(c,archive,STOCK,Set.of(),excluded,true,false,b)) {
            while (!search.step()) {
                var current = search.result();
                if (current == null) continue;
                for (var row : rows(current)) if (!check(row, c, excluded)) throw new AssertionError(
                        "Stale word visible during review " + row.recipes().keySet());
                if (mode.contains("Cut")) break;
            }
            var result=search.result();
            for(var p:rows(result)) if(!check(p,c,excluded)) throw new AssertionError(
                    (p==result?"primary":"option")+" reintroduced rejected "+p.recipes().keySet());
        }
        if(b.reservedBytes()!=0) throw new AssertionError("charge leak");
    }

    private static void interrupt(boolean cheap, String mode) {
        var route = cheap(cheap ? 4 : 6);
        var catalog = new ArrayList<>(CATALOG);
        catalog.add(route);
        var compiler = new GraphCompiler<>(catalog);
        var incumbent = new GraphPlan<>("G", 1, false, new PlanStep.Batch("shortcut", 1), Map.of("shortcut", route),
                route.inputs(), Map.<String,Long>of(), Map.of("B", route.inputs().get("B")),
                PlanningStatus.refill(false), 0, 0);
        var direct = new GraphPlan<>("G", 1, false, new PlanStep.Batch("finish", 1), Map.of("finish", CATALOG.get(2)),
                A10, Map.<String,Long>of(), A10, PlanningStatus.refill(false), 0, 0);
        var original = incumbent.withAlternatives(List.of(direct));
        var fresh = canonical(compiler);
        var required = rows(fresh);
        required.addAll(rows(original));
        for (var p : required) {
            PlanVerifier.verify(p.fundedForVerification());
            if (!check(p, compiler, Set.of())) throw new AssertionError("Invalid input");
            p.markNetProductionVerified();
        }

        boolean[] end = {false};
        var b = new PlanningBudget(1000, 1_000_000, 16L << 20, () -> false, () -> end[0] ? 2_000_000_000L : 0L);
        try (var work = new CountPayments<>(compiler, original, STOCK, Set.of(), Set.of(), true, false, b)) {
            work.retainUnchanged(false);
            work.inherit(fresh);
            boolean admitted = false;
            try {
                while (!work.step()) {
                    if (!work.incorporated(fresh)) continue;
                    admitted = true;
                    if (mode.equals("yield")) break;
                    if (mode.equals("cut")) end[0] = true;
                }
            } catch (PlanningBudget.Exhausted ex) {
                if (!end[0] || ex.limit() != PlanningStatus.Stop.TIMEOUT) throw ex;
            }
            var result = work.result();
            if (!admitted || !work.checkedOptions(result))
                throw new AssertionError("Incomplete archive handoff");
            for (var p : rows(result)) {
                if (!check(p, compiler, Set.of()) || p.status().executable()) throw new AssertionError("Invalid import");
                PlanVerifier.verify(p.fundedForVerification());
            }
            for (var p : required) if (rows(result).stream().noneMatch(q -> SeedPortfolio.dominates(q, p)))
                throw new AssertionError("Lost paid option " + p.initial());
        }
        if (b.reservedBytes() != 0) throw new AssertionError("Leaked transfer");
    }

    // One make/return loop nets one A per feed. Starting at A=9 needs
    // one loop, starting at A=1 needs nine. One ore buys two feed. The
    // shortcut spends Y and cannot dominate any of these Y-free words.
    private static void graphTrades(boolean reverse) {
        var recipes = new ArrayList<>(CATALOG);
        recipes.add(reverse ? 0 : recipes.size(), cheap(4));
        var compiler = new GraphCompiler<>(recipes);
        var b = budget();
        var plan = new GraphPlanner<>(compiler).plan("G", 1, STOCK, false, true, b);
        var expected = new HashSet<>(List.of(Map.of("A", 9L, "feed", 1L), Map.of("A", 9L, "ore", 1L),
                Map.of("A", 1L, "feed", 9L), Map.of("A", 1L, "ore", 5L), Map.of("A", 8L, "B", 1L), B5));
        for (var p : rows(plan)) {
            if (!check(p, compiler, Set.of())) throw new AssertionError("invalid graph bill " + p.initial());
            PlanVerifier.verifyRuntimeInventory(p.fundedForVerification());
            if (p.initial().equals(p.missing())) expected.remove(p.initial());
        }
        if (!expected.isEmpty()) throw new AssertionError("missing graph trades " + expected);
        if (b.reservedBytes() != 0) throw new AssertionError("graph trade leak");
    }

    private static void lifetime(boolean explore, int stop) {
        var cancelled = new boolean[1];
        long cap = stop < 0 ? 32L << 10 : 128L << 10;
        var b = new PlanningBudget(0, 160_000, 160_000, 0, cap, () -> cancelled[0], System::nanoTime);
        long sibling = 96;
        b.reserve(sibling);
        var compiler = new GraphCompiler<>(CATALOG);
        var work = CountPayments.fromRequest(compiler, "G", 1, Map.of(), Set.of(), Map.of(), Set.of(),
                false, true, b).exploreAllocations(explore).deferDiagnostics();
        GraphPlan<String> result;
        try (work) {
            int steps = 0;
            while (!work.step()) {
                if (++steps != stop) continue;
                cancelled[0] = true;
                try {
                    work.step();
                    throw new AssertionError("Ignored cancellation");
                } catch (java.util.concurrent.CancellationException expected) {
                    break;
                }
            }
            result = work.result();
            if (result != null && !work.checkedOptions(result))
                throw new AssertionError("Unverified receipt");
        }
        work.close();
        if (b.reservedBytes() != sibling || b.peakBytes() > cap) throw new AssertionError("Ownership");
        b.release(sibling);
        if (result == null) {
            if (!cancelled[0]) throw new AssertionError("Lost receipt");
            return;
        }
        var words = new ArrayList<>(result.alternatives());
        words.add(result);
        boolean loan = false, trade = false;
        for (var p : words) {
            AnytimeCaptureChecks.replay(p, Map.of(), "G", 1);
            if (p.status().executable()) throw new AssertionError("No stock");
            loan |= p.missing().equals(Map.of("B", 5L));
            trade |= p.missing().containsKey("ore");
        }
        if (!cancelled[0] && (!loan || !trade)) throw new AssertionError("Lost loan or feed");
    }

    public static void main(String[] args) {
        for (boolean explore : new boolean[]{false, true}) {
            for (int stop = 1; stop <= 4096; stop *= 2) lifetime(explore, stop);
            lifetime(explore, -1);
        }
        graphTrades(false);
        graphTrades(true);
        for (String mode : List.of("better", "tie", "worse", "reverse")) run(mode);
        for (String mode : List.of("whole", "yield", "cut"))
            for (boolean cheap : new boolean[]{false, true}) interrupt(cheap, mode);
        for (String mode : List.of("allowed", "deny", "gone", "alias", "aliasCut", "denyCut"))
            for (boolean reverse : new boolean[]{false, true}) bindings(mode, reverse);
    }
}
