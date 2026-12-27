// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** Both sides of a fractional split can already be closed while scoring the variable. */
public final class CountComplementProbeTest {
    private static final BigInteger Z = BigInteger.ZERO, O = BigInteger.ONE;

    private static GraphRecipe<String> edge(String name, String a, String b, String p, String q) {
        return new GraphRecipe<>(name, name, List.of(new GraphRecipe.Slot<>(a, 1),
                new GraphRecipe.Slot<>(b, 1)), Map.of(p, 1L, q, 1L));
    }

    public static void main(String[] args) {
        for (String mode : args.length == 0 ? new String[]{"one", "oneold", "guard", "root",
                "guardold", "rootold", "reverse", "score", "memory"} : args) run(mode);
    }

    private static void run(String arg) {
        String mode = arg.replace("old", "");
        boolean guard = mode.equals("guard"), one = mode.equals("one"), refused = mode.equals("memory");
        var rules = new ArrayList<>(List.of(edge("x", "A", "B", "P", "Q"),
                edge("y", "B", "C", "Q", "R"), edge("z", "C", "A", "R", "P")));
        if (guard) rules.add(new GraphRecipe<>("backup", "backup", List.of(new GraphRecipe.Slot<>("D", 1)),
                Map.of("P", 1L, "Q", 1L, "R", 1L)));
        if (mode.equals("reverse")) Collections.reverse(rules);
        var compiler = new GraphCompiler<>(rules);
        var stock = Map.of("A", 1L, "B", 1L, "C", 1L, "D", 1L);
        var seeds = one ? Map.of("Q", 1L) : Map.of("Q", 1L, "R", 1L);
        var b = new PlanningBudget(0, 4_000_000, 1_000_000, 0, 64L << 20,
                () -> false, System::nanoTime, !arg.endsWith("old"));
        try (var model = RecipeCountModel.create(compiler, "P", 1, stock, seeds, Set.of(), Set.of(), false, b);
             var execution = CountExecution.deferred(model, b)) {
            int n = model.recipes.size(), x = -1, backup = -1;
            for (int i = 0; i < n; i++) {
                if (model.recipes.get(i).id().equals("x")) x = i;
                if (model.recipes.get(i).id().equals("backup")) backup = i;
            }
            if (x < 0 || n != rules.size()) throw new AssertionError("missing recipe");
            List<ExactLinearProgram.Constraint> restrictions = guard ?
                    List.of(new ExactLinearProgram.Constraint(Map.of(backup, O), Z)) : List.of();
            try (var branch = new IntegerCountBranch<>(model, execution, "P", 1, stock, seeds,
                    Set.of(), false, false, b, System.nanoTime(), restrictions)) {
                branch.linearConstraints = new ArrayList<>(model.constraints);
                branch.linearConstraints.addAll(restrictions);
                branch.lower = new BigInteger[n]; branch.upper = new BigInteger[n];
                Arrays.fill(branch.lower, Z); Arrays.fill(branch.upper, O);
                // Keep the original coordinates by declining optional substitutions.
                long hold = b.availableBytes();
                b.reserve(hold);
                try { branch.reduction = new CountReduction(branch.linearConstraints, branch.lower, branch.upper, b); }
                finally { b.release(hold); }
                if (!branch.reduction.step() || branch.reduction.variables() != n) throw new AssertionError("expected identity");
                var rows = branch.reduction.rows();
                var point = new ExactRational[n];
                Arrays.fill(point, new ExactRational(O, BigInteger.TWO));
                if (guard) point[backup] = ExactRational.ZERO;
                for (var row : rows) {
                    var total = ExactRational.ZERO;
                    for (var e : row.terms().entrySet()) total = total.add(point[e.getKey()].multiply(ExactRational.of(e.getValue())));
                    if (total.compareTo(ExactRational.of(row.upper())) > 0) throw new AssertionError("invalid LP point " + row);
                }
                for (int side = 0; side < 2; side++) {
                    var test = new ArrayList<>(rows);
                    test.add(new ExactLinearProgram.Constraint(Map.of(x, side == 0 ? O : O.negate()),
                            side == 0 ? Z : O.negate()));
                    try (var check = new CountBounds(n, test, b, rows.size())) {
                        while (!check.step()) {}
                        if (check.blocked() == (one && side == 1)) throw new AssertionError("wrong split premise");
                    }
                }
                branch.initialized = branch.compiled = true;
                branch.branchProbePoint = point;
                hold = refused ? b.availableBytes() : 0;
                if (hold > 0) b.reserve(hold);
                try {
                    branch.branchProbe = new CountBranchProbe(rows, branch.lower, branch.upper, point, x, b);
                    if (mode.equals("score")) branch.branchProbe.objective(model.objective(true));
                } finally { b.release(hold); }
                for (int round = 0; round < 16 && branch.state == IntegerCountBranch.State.OPEN; round++)
                    branch.run(4096, List.of(), List.of(), List.of(), null, () -> false);
                if (one || refused) {
                    if (branch.assumptionsClosed || branch.proofContradiction || branch.state == IntegerCountBranch.State.DEAD)
                        throw new AssertionError("incomplete probe promoted");
                } else if (branch.state != IntegerCountBranch.State.DEAD || !branch.assumptionsClosed ||
                        branch.proofContradiction == guard || !branch.children.isEmpty())
                    throw new AssertionError("proved split was discarded " + arg);
            }
        } finally {
            if (b.reservedBytes() != 0) throw new AssertionError("budget leak " + b.reservedBytes());
        }
    }
}
