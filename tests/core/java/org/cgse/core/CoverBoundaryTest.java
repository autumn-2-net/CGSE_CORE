// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** Backward witnesses and startup closures are local to these exact stock and goal vectors. */
public final class CoverBoundaryTest {
    private static final GraphRecipe<String> MAKE = new GraphRecipe<>("m", "m",
            List.of(new GraphRecipe.Slot<>("x", 1)), Map.of("t", 1L));

    public static void main(String[] args) {
        for (String mode : args.length == 0 ? new String[]{"base", "big", "one", "pair", "local", "room", "no", "closed", "localClosed", "journal", "guard", "forbid"} : args)
            run(mode);
    }

    private static void run(String mode) {
        boolean blocked = Set.of("no", "closed", "journal", "forbid", "guard", "localClosed").contains(mode);
        int units = Set.of("pair", "big").contains(mode) ? 2 : 1;
        long max = switch (mode) {
            // x,t. Startup exclusion for the single disabled recipe completes on
            // the seventh charged operation. A one- or two-firing predecessor
            // has been compared to the entire stock by operation 22.
            case "one", "pair" -> 22L;
            case "closed", "journal" -> 7L;
            case "guard" -> 4L;
            default -> 1_000_000L;
        };
        long local = switch (mode) {
            case "local" -> 23L;
            case "localClosed" -> 8L;
            default -> 65536L;
        };
        var budget = new PlanningBudget(0, max, mode.equals("room") ? 384L : 65536L, () -> false, System::nanoTime);
        var archive = new CountProof.Journal(1);
        if (mode.equals("journal")) budget.proofJournal(archive);
        boolean witnessOnly = !blocked || mode.equals("forbid");
        var stock = Map.of("x", BigInteger.valueOf(blocked ? 0 : units));
        var goals = Map.of("t", BigInteger.valueOf(units));
        try (var search = new BackwardCoverability<>(List.of(MAKE), stock, goals, Set.of(), List.of(), budget, local, witnessOnly)) {
            try {
                while (!search.step()) {}
            } catch (PlanningBudget.Exhausted stop) {
                if (!mode.equals("guard") || stop.limit() != PlanningBudget.Limit.SEARCH_LIMIT) throw stop;
            }
            System.out.println(mode + " local=" + local + " spent=" + budget.nodes() + " result=" + search.result());
            if (mode.equals("guard") || mode.equals("forbid")) {
                if (search.result() != null && search.result() != BackwardCoverability.Result.UNKNOWN)
                    throw new AssertionError("premature or prohibited negative conclusion");
            } else if (blocked) {
                if (search.result() != BackwardCoverability.Result.CLOSED || search.witness() != null)
                    throw new AssertionError("lost startup exclusion");
                if (mode.equals("journal") && !archive.truncated()) throw new AssertionError("no archive fault");
            } else {
                if (search.result() != BackwardCoverability.Result.WITNESS || search.witness() == null)
                    throw new AssertionError("lost backward witness");
                PlanVerifier.verify(new GraphPlan<>("t", units, false, search.witness(), Map.of("m", MAKE),
                        Map.of("x", (long) units), Map.of(), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0));
            }
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("leaked backward state");
    }
}
