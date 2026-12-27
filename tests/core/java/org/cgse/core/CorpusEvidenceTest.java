// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import static java.math.BigInteger.*;

/** Test the drivers without needing a faulty solver to return malformed data. */
public final class CorpusEvidenceTest {
    private static void check(boolean yes, String reason) {
        if (!yes) throw new AssertionError(reason);
    }

    private static String audit(String expected, BigInteger[] vector, boolean negative, BigInteger high,
                                long coefficient, long rhs) {
        var row = new ExactLinearProgram.Constraint(Map.of(0, valueOf(coefficient)), valueOf(rhs));
        return CountModelRegression.check(expected, List.of(row), new BigInteger[]{valueOf(-2)},
                new BigInteger[]{high}, new CountModelReplay.Result(vector, negative));
    }

    private static void reject(Runnable fault) {
        try { fault.run(); }
        catch (AssertionError correct) { return; }
        throw new AssertionError("Malformed evidence accepted");
    }

    private static GraphRecipe<String> recipe(String key, long input, String product) {
        return new GraphRecipe<>(key, key, List.of(new GraphRecipe.Slot<>(key, input)), Map.of(product, 1L));
    }

    public static void main(String[] args) {
        BigInteger[] x = {ONE};
        check(audit("UNKNOWN", x, false, TWO, 2, 2).isEmpty(), "feasible witness");
        reject(() -> audit("UNKNOWN", x, true, TWO, 2, 2));
        reject(() -> audit("UNKNOWN", new BigInteger[]{}, false, TWO, 2, 2));
        reject(() -> audit("UNKNOWN", new BigInteger[]{ONE, ONE}, false, TWO, 2, 2));
        reject(() -> audit("UNKNOWN", new BigInteger[]{null}, false, TWO, 2, 2));
        reject(() -> audit("UNKNOWN", x, false, ZERO, 2, 2));
        reject(() -> audit("UNKNOWN", x, false, TWO, 2, 1));
        reject(() -> audit("UNSAT", x, false, TWO, 2, 2));
        reject(() -> audit("SAT", null, true, TWO, 2, -12));
        reject(() -> audit("CONFLICT", x, false, TWO, 2, 2));
        check(audit("UNKNOWN", null, true, null, -1, -5).equals("pending"), "unbounded minimum");
        check(audit("UNKNOWN", null, true, valueOf(-3), 2, 1).equals("empty_domain"), "empty box");
        for (int a = -4; a <= 4; a++) for (int b = -10; b <= 10; b++) {
            boolean exists = false;
            for (int i = -2; i <= 2; i++) if (a * i <= b) exists = true;
            if (-2 * a <= b) {
                int coefficient = a, rhs = b;
                reject(() -> audit("UNKNOWN", null, true, TWO, coefficient, rhs));
                continue;
            }
            check(audit("UNKNOWN", null, true, TWO, a, b).equals(exists ? "pending" : "box_conflict"),
                    "incorrect row bound " + a + "/" + b);
        }
        var huge = ONE.shiftLeft(200);
        var lower = new BigInteger[]{huge, ZERO};
        var upper = new BigInteger[]{null, huge};
        var contradiction = new ExactLinearProgram.Constraint(Map.of(0, TWO, 1, ONE.negate()), huge.subtract(ONE));
        var unknown = new CountModelReplay.Result(null, true);
        check(CountModelRegression.check("UNKNOWN", List.of(contradiction), lower, upper, unknown).equals("box_conflict"),
                "large exact minimum");
        var grow = recipe("ore", 1, "goal");
        var returned = recipe("goal", 1, "goal");
        var stock = Map.of("ore", 1L, "goal", 1L);
        check(CorpusRegression.negativeEvidence("goal", 2, stock, Set.of(), List.of(grow)).equals("pending"), "reachable");
        check(CorpusRegression.negativeEvidence("goal", 2, stock, Set.of(), List.of(returned)).equals("no_target_gain"), "no net goal");
        check(CorpusRegression.negativeEvidence("goal", 2, Map.of(), Set.of(), List.of(grow)).equals("no_first_firing"), "no start");
        check(CorpusRegression.negativeEvidence("goal", 2, Map.of(), Set.of("ore"), List.of(grow)).equals("pending"), "external");
        check(CorpusRegression.negativeEvidence("goal", 2, Map.of(), Set.of("goal"), List.of()).equals("pending"), "external target");
        check(CorpusRegression.negativeEvidence("goal", 1, stock, Set.of(), List.of()).equals("pending"), "already stocked");
        var config = new GraphRecipe<>("config", "config",
                List.of(new GraphRecipe.Slot<>("goal", 1, 0, true)), Map.of("goal", 1L));
        check(CorpusRegression.negativeEvidence("goal", 2, Map.of(), Set.of(), List.of(config)).equals("pending"), "configuration");
    }
}
