// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** Check the scope of an original-arc certificate obtained while servicing a child. */
public final class CountSupportBranchTest {
    private static GraphRecipe<String> recipe(String name, String input, Map<String, Long> products) {
        return new GraphRecipe<>(name, name, List.of(new GraphRecipe.Slot<>(input, 1)), products);
    }

    public static void main(String[] args) throws Exception {
        for (String mode : args.length == 0 ? new String[]{"root", "open", "local", "child", "cut", "plain",
                "childold", "cutold", "openold", "localold"} : args) run(mode);
    }

    @SuppressWarnings("unchecked")
    private static void run(String arg) throws Exception {
        String mode = arg.replace("old", "");
        boolean open = mode.equals("open") || mode.equals("local");
        var rules = List.of(recipe("start", "A", Map.of("B", 1L)),
                recipe("finish", "B", Map.of("T", 1L, "A", 1L)),
                recipe("seed", "ore", Map.of("A", 1L)));
        var compiler = new GraphCompiler<>(rules);
        Map<String, Long> stock = open ? Map.of("ore", 1L) : Map.of();
        var b = new PlanningBudget(0, 1_000_000, 1_000_000, 0, 64L << 20,
                () -> false, System::nanoTime, !arg.endsWith("old"));
        if (!mode.equals("plain")) b.proofJournal(new CountProof.Journal(4L << 20));
        long start = System.nanoTime();
        try (var owner = new IntegerCountSearch<>(compiler, "T", 1, stock, Map.of(), Set.of(), Set.of(),
                false, false, b, start)) {
            var f = IntegerCountSearch.class.getDeclaredField("pending");
            f.setAccessible(true);
            var pending = (Deque<IntegerCountBranch<String>>) f.get(owner);
            var root = pending.getFirst();
            var model = root.model;
            int seed = -1;
            for (int i = 0; i < model.recipes.size(); i++) if (model.recipes.get(i).id().equals("seed")) seed = i;
            if (seed < 0) throw new AssertionError("seed recipe missing from original closure");
            var guard = new ExactLinearProgram.Constraint(Map.of(seed, BigInteger.ONE), BigInteger.ZERO);
            var child = new IntegerCountBranch<>(model, root.execution, "T", 1, stock, Map.of(), Set.of(),
                    false, false, b, start, mode.equals("root") ? List.of() : List.of(guard));
            pending.addFirst(child);
            var selected = model.recipes.stream().map(r -> r.id().equals("seed") ? BigInteger.ZERO : BigInteger.ONE)
                    .toArray(BigInteger[]::new);
            // Set only the entry stage, before any exploration. The untouched
            // primary owner stays pending. No result or proof flag is assigned.
            if (mode.equals("local")) {
                // Original ore permits startup. The contradictory assumptions
                // seed<=0 and seed>=1 must stay local.
                pending.removeFirst().close();
                child = new IntegerCountBranch<>(model, root.execution, "T", 1, stock, Map.of(), Set.of(),
                        false, false, b, start, List.of(guard, new ExactLinearProgram.Constraint(
                                Map.of(seed, BigInteger.ONE.negate()), BigInteger.ONE.negate())));
                pending.addFirst(child);
            } else {
                child.initialized = true;
                child.supportSearch = new CountSupportSearch<>(model, selected, b);
            }
            var support = child.supportSearch;
            owner.step();
            if (mode.equals("cut")) b.charge(b.remainingWork());
            if (mode.equals("local")) {
                if (!child.assumptionsClosed || child.proofContradiction || owner.infeasible())
                    throw new AssertionError("guarded arithmetic contradiction escaped");
            } else {
                if (support.result() != CountSupportSearch.Result.CLOSED ||
                        support.cut().terms().isEmpty() == open)
                    throw new AssertionError("wrong physical boundary " + b.diagnostics());
                if (b.proofJournal() != null) {
                    var entries = b.proofJournal().executions();
                    if (entries.size() != 1 || entries.get(0).inputs().size() != 3 ||
                            !entries.get(0).marked().equals(open ? Set.of(seed) : Set.of()) ||
                            ExecutionProof.verify(entries.get(0), 1_000_000) != CountProof.Verdict.VERIFIED)
                        throw new AssertionError("incomplete original arc replay " + entries);
                }
                System.out.println(arg + " child=" + child.state + " guarded=" + !child.current.isEmpty() +
                        " rootPending=" + pending.contains(root) + " cut=" + support.cut() +
                        " owner=" + owner.infeasible() + " " + b.diagnostics());
                if (owner.infeasible() == open) throw new AssertionError("wrong whole-model closure " + arg);
            }
            if (open) {
                while (!owner.step()) {}
                if (owner.infeasible() || owner.result() == null) throw new AssertionError("lost seed route");
                PlanVerifier.verify(owner.result());
                PlanVerifier.verifyRuntimeInventory(owner.result());
            }
        } finally {
            if (b.reservedBytes() != 0) throw new AssertionError("budget leak " + b.reservedBytes());
        }
    }
}
