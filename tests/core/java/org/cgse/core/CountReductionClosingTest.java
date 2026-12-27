// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import static java.math.BigInteger.*;

/** A full, independently checked Hall deficit precedes optional cut retention and optimization. */
public final class CountReductionClosingTest {
    public static void main(String[] args) throws Exception {
        for (String mode : args.length == 0 ? new String[]{"hall", "memory", "guard", "spare", "residue", "residueOk"} : args)
            run(mode);
    }

    @SuppressWarnings("unchecked")
    private static void run(String mode) throws Exception {
        boolean guard = mode.equals("guard"), enough = mode.equals("spare"), sparse = mode.startsWith("residue");
        int demands = 4, resources = guard || enough ? 4 : 3;
        var recipes = new ArrayList<GraphRecipe<String>>();
        var consume = new ArrayList<GraphRecipe.Slot<String>>();
        var stock = new LinkedHashMap<String, Long>();
        var banned = new LinkedHashMap<Integer, BigInteger>();
        if (sparse) {
            // Balance requires x+2y=10, x+2z=11. Pairwise interval
            // propagation alone need not see contradictory parities of x.
            recipes.add(new GraphRecipe<>("x", "x", List.of(new GraphRecipe.Slot<>("p", 1),
                    new GraphRecipe.Slot<>("q", 1)), Map.of("A", 1L, "B", 1L)));
            recipes.add(new GraphRecipe<>("y", "y", List.of(new GraphRecipe.Slot<>("p", 2)), Map.of("A", 2L)));
            recipes.add(new GraphRecipe<>("z", "z", List.of(new GraphRecipe.Slot<>("q", 2)), Map.of("B", 2L)));
            long q = mode.equals("residueOk") ? 10L : 11L;
            consume.add(new GraphRecipe.Slot<>("A", 10));
            consume.add(new GraphRecipe.Slot<>("B", q));
            stock.put("p", 10L);
            stock.put("q", q);
        } else {
            for (int j = 0; j < resources; j++) stock.put("r"+j, 1L);
            for (int i = 0; i < demands; i++) {
                consume.add(new GraphRecipe.Slot<>("g"+i, 1));
                stock.put("a"+i, 1L);
                for (int j = 0; j < resources; j++) {
                    String id = "g"+i+"r"+j;
                    recipes.add(new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>("a"+i, 1),
                            new GraphRecipe.Slot<>("r"+j, 1)), Map.of("g"+i, 1L)));
                }
            }
        }
        recipes.add(new GraphRecipe<>("finish", "finish", consume, Map.of("goal", 1L)));
        var compiler = new GraphCompiler<>(recipes);
        var b = new PlanningBudget(0, 2_000_000, 2_000_000, 0, 64L << 20, () -> false, System::nanoTime, true);
        var journal = new CountProof.Journal(16L << 20);
        b.proofJournal(journal);
        var field = IntegerCountSearch.class.getDeclaredField("pending");
        field.setAccessible(true);
        try (var owner = new IntegerCountSearch<>(compiler, "goal", 1, stock, Map.of(), Set.of(), Set.of(),
                false, true, b, 1)) {
            var pending = (Deque<IntegerCountBranch<String>>) field.get(owner);
            var root = pending.getFirst();
            var model = root.model;
            int n = model.recipes.size();
            var low = new BigInteger[n];
            var high = new BigInteger[n];
            for (int i = 0; i < n; i++) {
                String id = model.recipes.get(i).id();
                boolean finish = id.equals("finish");
                low[i] = finish ? ONE : ZERO;
                high[i] = !sparse || finish ? ONE : valueOf(11L);
                if (guard && id.endsWith("r3")) {
                    banned.put(i, ONE);
                    high[i] = ZERO;
                }
            }
            var assumptions = guard ? List.of(new ExactLinearProgram.Constraint(banned, ZERO)) :
                    List.<ExactLinearProgram.Constraint>of();
            // Select the reduced frontier before any cheaper arm runs.
            // These domains are consequences of stock and the single finish.
            try (var br = new IntegerCountBranch<>(model, root.execution, "goal", 1, stock, Map.of(), Set.of(),
                    false, true, b, 1L, assumptions)) {
                br.initialized = true;
                br.linearConstraints = new ArrayList<>(model.constraints);
                br.linearConstraints.addAll(assumptions);
                if (sparse) {
                    // Project the forced finish once, as a root propagation
                    // can do before handing the residual equalities to CRT.
                    var ids = model.recipes.stream().map(GraphRecipe::id).toList();
                    for (var source : List.of("y", "z")) {
                        long demand = stock.get(source.equals("y") ? "p" : "q");
                        br.linearConstraints.add(new ExactLinearProgram.Constraint(Map.of(ids.indexOf("x"), ONE.negate(),
                                ids.indexOf(source), TWO.negate()), valueOf(-demand)));
                    }
                }
                br.lower = low; br.upper = high;
                br.reduction = new CountReduction(br.linearConstraints, low, high, b);
                br.reduction.strengthenCapacities();
                var hallSlot = CountReduction.class.getDeclaredField("hall");
                hallSlot.setAccessible(true);
                boolean sound = enough || mode.equals("residueOk");
                boolean certificate = false, pressured = false;
                for (int turn = 0; turn < 4096; turn++) {
                    long withheld = 0;
                    if (mode.equals("memory") && hallSlot.get(br.reduction) != null) {
                        withheld = b.availableBytes();
                        b.reserve(withheld);
                        pressured = true;
                    }
                    try { br.run(1, List.of(), List.of(), List.of(), null, () -> false); }
                    finally { if (withheld != 0) b.release(withheld); }
                    for (var d : journal.derivations()) if (d.scope().equals("hall_deficit")) {
                        if (CountProof.verify(d, 2_000_000) != CountProof.Verdict.VERIFIED)
                            throw new AssertionError("Hall certificate failed verification");
                        certificate = true;
                    }
                    if (sparse && b.diagnostics().contains("blocked=true")) certificate = true;
                    if (certificate || br.state != IntegerCountBranch.State.OPEN || sound && br.compiled) break;
                }
                System.out.println(mode + " physicalRoot=" + br.proofContradiction + " state=" + br.state +
                        " certificate=" + certificate + " work=" + b.nodes() + " " + b.diagnostics());
                if (certificate == sound || mode.equals("memory") && !pressured)
                    throw new AssertionError("Did not reach the selected proof arm");
                if (br.proofContradiction != (!sound && !guard) || (br.state == IntegerCountBranch.State.DEAD) == sound)
                    throw new AssertionError("Lost certified conclusion or promoted a local guard");
            }
        }
        if (b.reservedBytes() != 0) throw new AssertionError("Leak " + b.reservedBytes());
    }
}
