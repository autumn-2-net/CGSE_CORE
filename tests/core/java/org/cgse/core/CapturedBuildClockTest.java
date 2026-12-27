// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** Same input, same charge at the first allocation step. No reflection or owner mutation. */
public final class CapturedBuildClockTest {
    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    public static void main(String[] args) {
        for (boolean next : new boolean[]{false, true})
            for (String mode : List.of("before","parked","split","search")) check(mode, next);
    }

    private static void check(String mode, boolean next) {
        boolean before = mode.equals("before");
        boolean search = mode.equals("search");
        boolean split = mode.equals("split");
        var b = new PlanningBudget(0, 65_536, 262_144, 8192, 64L << 20, () -> false, System::nanoTime, next);
        var input = new CapturedRecipe.Candidate<>(new CapturedRecipe.Amount<>("ore", 1), null, false);
        var recipe = new CapturedRecipe<>(List.of(new CapturedRecipe.Input<>(1, List.of(input))),
                List.of(new CapturedRecipe.Amount<>("T", 1), new CapturedRecipe.Amount<>("U", 1)), false, false);
        var entries = List.of(new CapturedCatalog.Entry<>("r", "binding", recipe));
        var producers = Map.of("T", List.of(0), "U", List.of(0));
        var stock = Map.of("ore", 1L);
        if (before) b.compilationCharge(16_384);
        try (var flow = new CapturedFlowAllocation<>(entries, producers, "T", 1, stock, Set.of(),
                Map.of(), true, b).symbolic(GraphMode.FULL, false)) {
            flow.startSymbolicSearch();
            if (split) check(!flow.step(), "fixture did not start building");
            if (search) b.charge(65_536 / 3);
            else if (!before) b.compilationCharge(16_384);
            long compile = b.compilationWork(), work = b.searchWork();
            boolean shared = flow.symbolicWorkRemaining();
            while (!flow.step()) {}
            var result = flow.results();
            System.out.println(mode + " next=" + next + " firstCompile=" + compile + " firstWork=" + work +
                    " sharedSearch=" + shared + " buildDelta=" + (b.compilationWork() - compile) + " variants=" + result);
            if (search) {
                check(!shared && result.isEmpty(), "suspended count model renewed a spent symbolic search window");
                return;
            }
            check(shared, "shared symbolic search was already spent");
            check(result.size() == 1 && result.get(0).entry() == 0 &&
                    result.get(0).ordinal().equals(BigInteger.ZERO) && result.get(0).firings().equals(BigInteger.ONE),
                    "another owner's compile time consumed this model's build allowance");
            try (var domain = recipe.domain(b)) {
                var resolved = domain.resolve(result.get(0).ordinal());
                var r = new GraphRecipe<>("r", "binding", resolved.slots(), resolved.outputs());
                check(r.inputs().equals(stock) && r.outputs().equals(Map.of("T", 1L, "U", 1L)),
                        "physical single firing does not fit initial stock");
            }
        } finally {
            check(b.reservedBytes() == 0, "retained workspace " + b.reservedBytes());
        }
    }
}
