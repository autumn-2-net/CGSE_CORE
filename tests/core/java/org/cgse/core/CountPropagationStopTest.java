// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Exact root contradiction must survive a local or global limit after the wave. */
public final class CountPropagationStopTest {
    private static final GraphRecipe<String> MAKE = new GraphRecipe<>("make", "make",
            List.of(new GraphRecipe.Slot<>("raw", 1)), Map.of("part", 1L));

    public static void main(String[] args) {
        for (String name : args.length == 0 ?
                new String[]{"global", "cache", "funded", "memory", "guard", "refused", "control"} : args)
            run(name);
    }

    private static void run(String name) {
        var compiler = new GraphCompiler<>(List.of(MAKE));
        if (name.equals("cache")) execute(compiler, "control");
        execute(compiler, name);
        // Tightening or relaxing inventory assumptions must remain order-local.
        if (name.equals("cache")) execute(compiler, "funded");
    }

    private static void execute(GraphCompiler<String> compiler, String name) {
        boolean funded = name.equals("funded"), memory = name.equals("memory");
        Map<String, Long> stock = funded || memory || name.equals("guard") || name.equals("refused") ? Map.of("raw", 1L) : Map.of();
        var b = new PlanningBudget(0, 1_000_000, 1_000_000, 0, memory ? 1L << 20 : 64L << 20,
                () -> false, System::nanoTime);
        if (name.equals("guard")) {
            // Count x is forced to 1. Only the guarded child x <= 0 is contradictory.
            var noRun = new ExactLinearProgram.Constraint(Map.of(0, BigInteger.ONE), BigInteger.ZERO);
            try (var model = RecipeCountModel.create(compiler, "part", 1, stock, Map.of(), Set.of(), Set.of(), true, b);
                 var execution = CountExecution.deferred(model, b);
                 var child = new IntegerCountBranch<>(model, execution, "part", 1, stock, Map.of(), Set.of(),
                         false, true, b, System.nanoTime(), List.of(noRun))) {
                while (child.state == IntegerCountBranch.State.OPEN) child.run(List.of(), List.of(), List.of(), null, () -> false);
                if (child.state != IntegerCountBranch.State.DEAD || child.proofContradiction)
                    throw new AssertionError("Guarded failure escaped its child domain");
            }
        } else try (var search = new IntegerCountSearch<>(compiler, "part", 1, stock, Map.of(),
                Set.of(), Set.of(), false, true, b, System.nanoTime())) {
            if (!search.prepare() || !search.admitted()) throw new AssertionError("Fixture was not admitted");
            if (memory) {
                long pressure = b.availableBytes();
                b.reserve(pressure);
                try {
                    while (!search.step()) {}
                } catch (PlanningBudget.Exhausted stop) {
                    if (stop.limit() != PlanningBudget.Limit.MEMORY_LIMIT) throw stop;
                } finally {
                    b.release(pressure);
                }
                if (search.infeasible() || search.result() != null)
                    throw new AssertionError("Refused workspace changed the feasible domain");
            } else if (name.equals("refused")) {
                // The first branch can start but cannot finish even its
                // domain scan. It must report the shared stop at the wave
                // boundary before its owner tries a different strategy.
                b.charge(b.remainingWork() - 1);
                try {
                    search.step();
                    throw new AssertionError("Refused worker returned a live cursor");
                } catch (PlanningBudget.Exhausted stop) {
                    if (stop.limit() != PlanningBudget.Limit.SEARCH_LIMIT || !b.workRejected() ||
                            search.infeasible() || search.result() != null)
                        throw new AssertionError("Budget exhaustion classified as an answer");
                }
            } else {
                if (name.equals("global")) {
                    // The first wave closes x >= 1 and x <= 0 by opposite singleton rows.
                    search.step();
                    b.charge(b.remainingWork());
                    if (!search.infeasible()) throw new AssertionError("Root proof lost before the next slice");
                }
                while (!search.step()) {}
                if (funded) {
                    if (search.infeasible() || search.result() == null) throw new AssertionError("Lost paid witness");
                    PlanVerifier.verify(search.result());
                } else if (!search.infeasible() || search.result() != null)
                    throw new AssertionError(name + " lost the complete count proof " + b.diagnostics());
            }
        }
        if (b.reservedBytes() != 0) throw new AssertionError("Leaked reservation " + b.reservedBytes());
    }
}
