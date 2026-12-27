// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** The closing proof needs no additional budget to export optional weaker deductions. */
public final class CountProofTransferTest {
    public static void main(String[] args) {
        for (String mode : args.length == 0 ? new String[]{"root", "guard", "domain"} : args) {
            if (mode.equals("domain")) domain();
            else linear(mode.equals("guard"));
        }
    }

    private static PlanningBudget budget() {
        return new PlanningBudget(0, 1_000_000, 1_000_000, 0, 64L << 20, () -> false, System::nanoTime, true);
    }

    private static void linear(boolean guarded) {
        var make = new GraphRecipe<>("make", "make", List.of(new GraphRecipe.Slot<>("raw", 1)), Map.of("part", 1L));
        var compiler = new GraphCompiler<>(List.of(make));
        Map<String, Long> stock = guarded ? Map.of("raw", 1L) : Map.of();
        var noRun = new ExactLinearProgram.Constraint(Map.of(0, BigInteger.ONE), BigInteger.ZERO);
        int firstLp = -1, firstBranch = -1;
        for (int grant = 0; grant <= 512 && firstBranch < 0; grant++) {
            var b = budget();
            try (var model = RecipeCountModel.create(compiler, "part", 1, stock, Map.of(), Set.of(), Set.of(), true, b);
                 var execution = CountExecution.deferred(model, b);
                 var branch = new IntegerCountBranch<>(model, execution, "part", 1, stock, Map.of(), Set.of(),
                         false, true, b, System.nanoTime(), guarded ? List.of(noRun) : List.of())) {
                // Enter the LP arm with the original model rows, bypassing other
                // algorithms that can solve this small fixture before an LP starts.
                branch.initialized = true;
                branch.compiled = true;
                branch.linearConstraints = new ArrayList<>(model.constraints);
                branch.globalRows = branch.linearConstraints.size();
                branch.linearConstraints.addAll(branch.current);
                var lp = new ExactLinearProgram(model.recipes.size(), branch.linearConstraints, model.objective(true), b);
                branch.linear = lp;
                b.charge(b.remainingWork() - grant);
                branch.run(1024, List.of(), List.of(), List.of(), null, () -> false);
                if (lp.result() == ExactLinearProgram.Result.INFEASIBLE && firstLp < 0) firstLp = grant;
                if (branch.state == IntegerCountBranch.State.DEAD) {
                    firstBranch = grant;
                    if (branch.proofContradiction == guarded ||
                            !branch.learnedChoices.contains(new CountConflict(branch.current)))
                        throw new AssertionError("Wrong proof guard");
                } else if (branch.proofContradiction || !branch.learnedChoices.isEmpty())
                    throw new AssertionError("Unfinished LP exported a proof");
            }
            if (b.reservedBytes() != 0) throw new AssertionError("LP leaked " + b.reservedBytes());
        }
        System.out.println("guarded=" + guarded + " first_lp=" + firstLp + " first_branch=" + firstBranch);
        if (firstLp <= 0 || firstLp != firstBranch)
            throw new AssertionError("LP proof lost in optional material learning");
    }

    private static void domain() {
        // Each of the four rows excludes one of the four assignments.
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        for (int x : new int[]{-1, 1}) for (int y : new int[]{-1, 1})
            rows.add(new ExactLinearProgram.Constraint(Map.of(0, BigInteger.valueOf(x), 1, BigInteger.valueOf(y)),
                    BigInteger.valueOf(Math.max(0, x) + Math.max(0, y) - 1L)));
        int firstProof = -1, firstDelivered = -1;
        for (int grant = 0; grant <= 1024 && firstDelivered < 0; grant++) {
            var b = budget();
            try (var arm = new CountDomainSearch(rows, new BigInteger[]{BigInteger.ZERO, BigInteger.ZERO},
                    new BigInteger[]{BigInteger.ONE, BigInteger.ONE}, b, 131072)) {
                b.charge(b.remainingWork() - grant);
                try {
                    while (!arm.step()) {}
                    if (arm.infeasible()) firstDelivered = grant;
                } catch (PlanningBudget.Exhausted stopped) {
                    if (stopped.limit() != PlanningBudget.Limit.SEARCH_LIMIT) throw stopped;
                }
                if (arm.infeasible() && firstProof < 0) firstProof = grant;
                if (arm.counts() != null) throw new AssertionError("Unsatisfiable model returned counts");
            }
            if (b.reservedBytes() != 0) throw new AssertionError("Domain search leaked " + b.reservedBytes());
        }
        System.out.println("first_proof=" + firstProof + " first_delivered=" + firstDelivered);
        if (firstProof <= 0 || firstProof != firstDelivered)
            throw new AssertionError("Finite-domain proof lost in optional conflict translation");
    }
}
