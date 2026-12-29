// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import static java.math.BigInteger.*;

/** A fully verified cut must be visible in the same charged operation. */
public final class CountFarkasClosingTest {
    public static void main(String[] args) {
        for (String mode : args.length == 0 ? new String[]{"direct", "unused", "edge", "stocked"} : args)
            run(mode);
    }

    private static void run(String mode) {
        // A goal needs one firing x, which costs two units of raw stock.
        // Integral floor proves x<=0. With two raw, x=1 is feasible.
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        boolean enough = mode.equals("stocked");
        rows.add(new ExactLinearProgram.Constraint(Map.of(0, ONE.negate()), ONE.negate()));
        rows.add(new ExactLinearProgram.Constraint(Map.of(0, TWO), enough ? TWO : ONE));
        int padding = mode.equals("edge") ? 58 : mode.equals("unused") ? 1 : 0;
        for (int i = 0; i < padding; i++)
            rows.add(new ExactLinearProgram.Constraint(Map.of(0, ONE), valueOf(i+3)));
        long paid = execute(rows, 1_000_000, !enough);
        execute(rows, paid, !enough);
        if (!enough && paid > 1) execute(rows, paid - 1, false);
    }

    private static long execute(List<ExactLinearProgram.Constraint> rows, long work, boolean expected) {
        var budget = new PlanningBudget(0, work, 64L << 20, () -> false, System::nanoTime);
        try (var proof = new CountFarkasProof(1, rows, budget)) {
            try {
                while (!proof.step()) {
                    if (proof.blocked()) throw new AssertionError("Premature shortage");
                }
            } catch (PlanningBudget.Exhausted stop) {
                if (stop.limit() != PlanningBudget.Limit.SEARCH_LIMIT || expected) throw stop;
            }
            if (proof.blocked() != expected) throw new AssertionError("Incorrect shortage at " + work);
            if (expected) verify(proof, rows);
            return budget.searchWork();
        } finally {
            if (budget.reservedBytes() != 0) throw new AssertionError("Leaked separator");
        }
    }

    private static void verify(CountFarkasProof proof, List<ExactLinearProgram.Constraint> rows) {
        if (proof.price(0) == null || proof.price(1) == null) throw new AssertionError("Missing price");
        BigInteger cost = ZERO, bound = ZERO;
        for (int i = 0; i < rows.size(); i++) {
            var price = proof.price(i);
            if (price == null) continue;
            if (price.weight().signum() < 0) throw new AssertionError("Negative weight");
            var row = rows.get(i);
            var coefficient = row.terms().get(0);
            var scale = coefficient.abs();
            cost = cost.add(coefficient.divide(scale).multiply(price.weight()));
            // The only non-unit scale in this model has a nonnegative RHS.
            bound = bound.add(row.upper().divide(scale).multiply(price.weight()));
        }
        if (cost.signum() < 0 || bound.signum() >= 0) throw new AssertionError("Invalid shortage proof");
    }
}
