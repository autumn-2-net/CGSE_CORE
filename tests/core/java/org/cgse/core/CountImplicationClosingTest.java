// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import static java.math.BigInteger.*;

/** A contradiction in the signed implication graph settles this domain before cut retention. */
public final class CountImplicationClosingTest {
    public static void main(String[] args) throws Exception {
        for (String mode : args.length == 0 ? new String[]{"root", "memory", "guard", "primer"} : args)
            run(mode);
    }

    @SuppressWarnings("unchecked")
    private static void run(String mode) throws Exception {
        boolean guard = mode.equals("guard"), sound = mode.equals("primer");
        // Binary x and y must agree. A finish needs 2x+y>=1, yet x+2y<=2.
        // The optional seed z breaks this with the actual sequence z,x,finish.
        var recipes = new ArrayList<GraphRecipe<String>>();
        recipes.add(new GraphRecipe<>("x", "x", List.of(new GraphRecipe.Slot<>("A", 1),
                new GraphRecipe.Slot<>("R", 1), new GraphRecipe.Slot<>("X", 1)), Map.of("B", 2L, "c", 2L)));
        recipes.add(new GraphRecipe<>("y", "y", List.of(new GraphRecipe.Slot<>("B", 1),
                new GraphRecipe.Slot<>("R", 2), new GraphRecipe.Slot<>("Y", 1)), Map.of("A", 2L, "c", 1L)));
        if (guard || sound)
            recipes.add(new GraphRecipe<>("z", "z", List.of(new GraphRecipe.Slot<>("seed", 1)), Map.of("A", 1L)));
        recipes.add(new GraphRecipe<>("finish", "finish", List.of(new GraphRecipe.Slot<>("c", 1),
                new GraphRecipe.Slot<>("E", 1)), Map.of("goal", 1L)));
        var stock = Map.of("R", 2L, "X", 1L, "Y", 1L, "E", 1L, "seed", 1L);
        int possible = 0;
        for (int x = 0; x <= 1; x++) for (int y = 0; y <= 1; y++)
            if (x <= 2*y + (sound ? 1 : 0) && y <= 2*x && 2*x+y >= 1 && x+2*y <= 2) possible++;
        if (possible != (sound ? 1 : 0)) throw new AssertionError("bad oracle");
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
            var assumptions = new ArrayList<ExactLinearProgram.Constraint>();
            for (int i = 0; i < n; i++) {
                String id = model.recipes.get(i).id();
                low[i] = id.equals("finish") ? ONE : ZERO;
                high[i] = ONE;
                if (guard && id.equals("z")) {
                    high[i] = ZERO;
                    assumptions.add(new ExactLinearProgram.Constraint(Map.of(i, ONE), ZERO));
                }
            }
            try (var br = new IntegerCountBranch<>(model, root.execution, "goal", 1, stock, Map.of(), Set.of(),
                    false, true, b, 1L, assumptions)) {
                br.initialized = true;
                br.linearConstraints = new ArrayList<>(model.constraints);
                br.linearConstraints.addAll(assumptions);
                br.lower = low; br.upper = high;
                br.reduction = new CountReduction(br.linearConstraints, low, high, b);
                var slot = CountReduction.class.getDeclaredField("implications");
                slot.setAccessible(true);
                boolean certificate = false, pressured = false;
                for (int turn = 0; turn < 2048; turn++) {
                    long withheld = 0;
                    if (mode.equals("memory") && slot.get(br.reduction) != null) {
                        withheld = b.availableBytes();
                        b.reserve(withheld);
                        pressured = true;
                    }
                    try { br.run(1, List.of(), List.of(), List.of(), null, () -> false); }
                    finally { if (withheld != 0) b.release(withheld); }
                    if (b.diagnostics().contains("contradictory_literals")) {
                        for (var d : journal.entries()) if (d.scope().equals("binary_implications")) {
                            if (CountProof.verify(d, 2_000_000) != CountProof.Verdict.VERIFIED)
                                throw new AssertionError("Implication certificate not replayable");
                            certificate = true;
                        }
                        break;
                    }
                    if (br.state != IntegerCountBranch.State.OPEN || sound && br.compiled) break;
                }
                System.out.println(mode + " physicalRoot=" + br.proofContradiction + " state=" + br.state +
                        " certificate=" + certificate + " work=" + b.nodes() + " " + b.diagnostics());
                if (certificate == sound || mode.equals("memory") && !pressured)
                    throw new AssertionError("Missing fixture condition");
                if (br.proofContradiction != (!sound && !guard) || (br.state == IntegerCountBranch.State.DEAD) == sound)
                    throw new AssertionError("Lost SCC proof or promoted a local guard");
            }
        }
        if (b.reservedBytes() != 0) throw new AssertionError("Leak " + b.reservedBytes());
    }
}
