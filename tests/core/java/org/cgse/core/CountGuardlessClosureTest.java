// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** A contradiction without local premises can be found by a child before its sibling has run. */
public final class CountGuardlessClosureTest {
    public static void main(String[] args) throws Exception {
        for (String mode : args.length == 0 ? new String[]{"guard", "guardold", "empty", "emptyold",
                "memory", "memoryold", "work", "workold"} : args) run(mode);
    }

    @SuppressWarnings("unchecked")
    private static void run(String arg) throws Exception {
        String mode = arg.replace("old", "");
        boolean local = mode.equals("guard");
        var compiler = new GraphCompiler<>(List.of(new GraphRecipe<>("cast", "cast",
                List.of(new GraphRecipe.Slot<>("raw", 1)), Map.of("T", 1L))));
        Map<String, Long> stock = local ? Map.of("raw", 1L) : Map.of();
        var b = new PlanningBudget(0, 1_000_000, 1_000_000, 0, 64L << 20,
                () -> false, System::nanoTime, !arg.endsWith("old"));
        long start = System.nanoTime();
        try (var owner = new IntegerCountSearch<>(compiler, "T", 1, stock, Map.of(), Set.of(), Set.of(),
                false, false, b, start)) {
            var f = IntegerCountSearch.class.getDeclaredField("pending");
            f.setAccessible(true);
            var root = ((Deque<IntegerCountBranch<String>>) f.get(owner)).getFirst();
            var guard = new ExactLinearProgram.Constraint(Map.of(0, BigInteger.ONE), local ? BigInteger.ZERO : BigInteger.TWO);
            var child = new IntegerCountBranch<>(root.model, root.execution, "T", 1, stock, Map.of(), Set.of(),
                    false, false, b, start, List.of(guard));
            try (child) {
                child.run(4096, List.of(), List.of(), List.of(), null, () -> false);
                if (!child.assumptionsClosed || child.state != IntegerCountBranch.State.DEAD)
                    throw new AssertionError("child did not close");
                if (child.learnedChoices.stream().anyMatch(c -> c.assumptions().isEmpty()) == local)
                    throw new AssertionError("unexpected conflict support");
                long held = mode.equals("memory") ? b.availableBytes() : 0;
                if (held > 0) b.reserve(held);
                if (mode.equals("work")) b.charge(b.remainingWork());
                try {
                    var merge = IntegerCountSearch.class.getDeclaredMethod("merge", List.class, boolean.class);
                    merge.setAccessible(true);
                    merge.invoke(owner, List.of(child), true);
                } finally { b.release(held); }
                if (owner.infeasible() == local) throw new AssertionError("wrong scope for " + arg);
            }
            if (local) {
                while (!owner.step()) {}
                if (owner.infeasible() || owner.result() == null) throw new AssertionError("lost funded root");
                PlanVerifier.verify(owner.result());
                PlanVerifier.verifyRuntimeInventory(owner.result());
            }
        } finally {
            if (b.reservedBytes() != 0) throw new AssertionError("leaked bytes " + b.reservedBytes());
        }
    }
}
