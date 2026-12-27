// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** An exact strongly branched LP produces an integer point, not just a score. */
public final class CountProbePointTest {
    private static final BigInteger Z = BigInteger.ZERO, O = BigInteger.ONE;

    private static GraphRecipe<String> edge(String id, String a, String p, String q, boolean needsTool) {
        var slots = new ArrayList<>(List.of(new GraphRecipe.Slot<>(a, 1)));
        var outputs = new LinkedHashMap<String, Long>();
        outputs.put(p, 1L); outputs.put(q, 1L);
        if (needsTool) {
            slots.add(new GraphRecipe.Slot<>("tool", 1));
            outputs.put("tool", 1L);
        }
        return new GraphRecipe<>(id, id, slots, outputs);
    }

    private static void run(String mode) {
        boolean second = mode.startsWith("two"), unseeded = mode.startsWith("blocked");
        boolean withTool = unseeded || mode.startsWith("tool");
        var rules = new ArrayList<GraphRecipe<String>>();
        var stock = new LinkedHashMap<String, Long>();
        var seeds = new LinkedHashMap<String, Long>();
        if (withTool && !unseeded) stock.put("tool", 1L);
        for (int j = 0; j < (second ? 2 : 1); j++) {
            rules.add(edge("x"+j, "A"+j, "P"+j, "Q"+j, withTool));
            rules.add(edge("y"+j, "B"+j, "Q"+j, "R"+j, withTool));
            rules.add(edge("z"+j, "C"+j, "R"+j, "P"+j, withTool));
            for (var k : List.of("A","B","C")) stock.put(k+j, 1L);
            for (var k : List.of("P","Q","R")) if (j > 0 || !k.equals("P")) seeds.put(k+j, 1L);
        }
        if (mode.startsWith("reverse")) Collections.reverse(rules);
        var compiler = new GraphCompiler<>(rules);
        var budget = new PlanningBudget(0, 4_000_000, 1_000_000, 0, 64L << 20,
                () -> false, System::nanoTime, !mode.endsWith("old"));
        try (var model = RecipeCountModel.create(compiler, "P0", 1, stock, seeds, Set.of(), Set.of(), false, budget);
             var execution = CountExecution.deferred(model, budget);
             var branch = new IntegerCountBranch<>(model, execution, "P0", 1, stock, seeds,
                     Set.of(), false, false, budget, System.nanoTime(), List.of())) {
            int n = model.recipes.size(), x = -1;
            for (int i = 0; i < n; i++) if (model.recipes.get(i).id().equals("x0")) x = i;
            if (n != rules.size() || x < 0) throw new AssertionError("recipe closure");
            branch.linearConstraints = new ArrayList<>(model.constraints);
            branch.lower = new BigInteger[n]; branch.upper = new BigInteger[n];
            Arrays.fill(branch.lower, Z); Arrays.fill(branch.upper, O);
            // Keep the coordinates identical to the registered recipes.
            long all = budget.availableBytes();
            budget.reserve(all);
            try { branch.reduction = new CountReduction(branch.linearConstraints, branch.lower, branch.upper, budget); }
            finally { budget.release(all); }
            if (!branch.reduction.step() || branch.reduction.variables() != n) throw new AssertionError("identity");
            var rows = branch.reduction.rows();
            var problem = new ArrayList<>(rows);
            problem.add(new ExactLinearProgram.Constraint(Map.of(x, O), Z));
            try (var oracle = new ExactLinearProgram(n, problem, model.objective(true), budget)) {
                while (!oracle.step()) {}
                boolean integral = Arrays.stream(oracle.point()).allMatch(ExactRational::integral);
                if (oracle.result() != ExactLinearProgram.Result.OPTIMAL || integral == second)
                    throw new AssertionError("strong LP premise");
            }
            var point = new ExactRational[n];
            Arrays.fill(point, new ExactRational(O, BigInteger.TWO));
            for (var row : rows) {
                var sum = ExactRational.ZERO;
                for (var term : row.terms().entrySet()) sum = sum.add(point[term.getKey()].multiply(ExactRational.of(term.getValue())));
                if (sum.compareTo(ExactRational.of(row.upper())) > 0) throw new AssertionError("infeasible parent");
            }
            branch.initialized = branch.compiled = true;
            branch.branchProbePoint = point;
            branch.branchProbe = new CountBranchProbe(rows, branch.lower, branch.upper, point, x, budget)
                    .objective(model.objective(true));
            long quantum = mode.startsWith("tiny") ? 1 : 4096;
            for (int i = 0; i < 65536 && branch.state == IntegerCountBranch.State.OPEN; i++)
                branch.run(quantum, List.of(), List.of(), List.of(), null, () -> false);
            System.out.println(mode + " state=" + branch.state + " pending=" + branch.children.size() +
                    " work=" + budget.searchWork() + " " + budget.diagnostics());
            if (second || unseeded) {
                if (branch.state != IntegerCountBranch.State.SPLIT || branch.children.size() < 2 ||
                        branch.proofContradiction || branch.assumptionsClosed)
                    throw new AssertionError("fractional or unstartable candidate swallowed the original split");
            } else {
                if (branch.state != IntegerCountBranch.State.FOUND || branch.plan == null ||
                        !branch.plan.feasible() || !branch.plan.missingExact().isEmpty() ||
                        !branch.plan.patternTimesExact().values().stream().reduce(Z, BigInteger::add).equals(BigInteger.TWO))
                    throw new AssertionError("threw away a complete integer point");
                PlanVerifier.verify(branch.plan);
            }
        } finally {
            if (budget.reservedBytes() != 0) throw new AssertionError("budget leak " + budget.reservedBytes());
        }
    }

    public static void main(String[] args) {
        if (args.length == 0) args = "two twoold blocked blockedold plain plainold reverse tool tiny".split(" ");
        for (String mode : args) run(mode);
    }
}
