// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** An exact snapshot can be one unit larger while the two long transfer views compare equal. */
public final class ExactSeedTest {
    static final BigInteger M = BigInteger.valueOf(Long.MAX_VALUE);
    static final BigInteger PLUS = M.add(BigInteger.ONE);

    static void run(String arg) {
        String mode = arg.replace("old", "");
        var seed = Map.of("S", Long.MAX_VALUE);
        var exact = PlanningInventory.exactSnapshot(Map.of("S", PLUS));
        if (!exact.equals(seed) || !PlanningInventory.exactAmount(exact, "S").equals(PLUS))
            throw new AssertionError("snapshot setup");
        if (mode.equals("fund") || mode.equals("emit") || mode.equals("delta")) {
            var forecast = mode.equals("delta") ? Map.of("S", Long.MAX_VALUE - 1) : seed;
            var required = PlanningInventory.requirements(exact, forecast,
                    mode.equals("emit") ? Map.of("S", 1L) : Map.of());
            if (!required.needed().equals(mode.equals("emit") ? Map.of() : Map.of("S", mode.equals("delta") ? 2L : 1L))
                    || !required.emitted().equals(mode.equals("emit") ? Map.of("S", 1L) : Map.of()))
                throw new AssertionError("lost suffix funding");
            return;
        }
        boolean wide = !(mode.equals("same") || mode.equals("wideStock") || mode.equals("under"));
        boolean bare = mode.equals("noRecipe");
        var recipe = new GraphRecipe<>("make", "make", List.of(new GraphRecipe.Slot<>("R", 1L)), Map.of("T", 1L));
        var compiler = new GraphCompiler<String>(bare ? List.of() : List.of(recipe));
        var stockS = mode.equals("wideStock") ? PLUS : mode.equals("under") ? M.subtract(BigInteger.ONE) : M;
        var stock = PlanningInventory.exactSnapshot(Map.of("R", BigInteger.ONE, "S", stockS));
        var old = new GraphPlan<>("T", 1, false, new PlanStep.Batch("make", 1), Map.of("make", recipe),
                Map.of("S", Long.MAX_VALUE, "R", 1L), seed, Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
        PlanVerifier.verify(old);
        PlanVerifier.verifyRuntimeInventory(old);
        var b = new PlanningBudget(0, 1_000_000, 1_000_000, 8192, 64L << 20,
                () -> false, System::nanoTime, !arg.endsWith("old"));
        GraphPlanningWork<String> request = null;
        try {
            try {
                request = new GraphPlanningWork<>(compiler, "T", 1, stock, Set.of(), wide ? exact : seed,
                        false, true, b);
            } catch (IllegalArgumentException refused) {
                if (!wide) throw refused;
                return;
            }
            if (!mode.equals("direct") && !bare) request.reuseCandidate(old);
            while (!request.step()) {}
            var plan = request.result();
            if (!wide && !mode.equals("under")) {
                if (!plan.feasible()) throw new AssertionError("supported seed refused");
                PlanVerifier.verify(plan);
                PlanVerifier.verifyRuntimeInventory(plan);
            } else {
                if (wide && (plan.result() == GraphPlan.Result.AMOUNT_LIMIT ||
                        plan.result() == GraphPlan.Result.UNSUPPORTED_PATTERN_SEMANTICS)) return;
                if (plan.result() == GraphPlan.Result.INFEASIBLE && !bare) return;
                if (plan.feasible() || !BigInteger.ONE.equals(plan.missingExact().get("S")) ||
                        !plan.initialExact().getOrDefault("S", BigInteger.ZERO).equals(stockS.add(BigInteger.ONE)) ||
                        bare && !BigInteger.ONE.equals(plan.missingExact().get("T")))
                    throw new AssertionError("S has no producer, one more unit is required");
            }
        } finally {
            if (request != null) request.close();
            if (compiler.cacheMetrics().activeSearches() != 0 || b.reservedBytes() != 0) throw new AssertionError("leak");
        }
    }

    public static void main(String[] args) {
        if (args.length == 0)
            args = "same wideStock under direct reuse noRecipe directold reuseold noRecipeold fund emit delta".split(" ");
        for (String arg : args) run(arg);
    }
}
