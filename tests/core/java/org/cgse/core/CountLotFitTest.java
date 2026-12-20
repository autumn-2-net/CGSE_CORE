// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import static java.math.BigInteger.*;

public final class CountLotFitTest {
    public static void main(String[] args) {
        for (int k = 0; k < 24; k++) swap(k);
        for (int k : new int[]{54, 70, 230}) imprecise(k);
        System.out.println("CountLotFitTest passed integral exchanges and exact retries outside double precision");
    }

    private static ExactLinearProgram.Constraint row(int a, int b, int c, long factor) {
        return new ExactLinearProgram.Constraint(Map.of(0, valueOf(a * factor), 1, valueOf(b * factor)),
                valueOf(c * factor));
    }

    private static void swap(int k) {
        // The rounded least-squares point (3,2) violates 4x+3y >= 19.
        // Each unit move makes the normalized cost worse. Only (4,1)
        // works: subtracting 3x+4y<=19 from 4x+3y>=19 gives x>=y,
        // and enumerating 0..4 for x leaves just this one feasible pair.
        var rows = new ArrayList<>(List.of(row(3, 4, 19, 1), row(6, 5, 29, k + 1),
                row(-6, -7, -28, 1_000), row(-4, -3, -19, 1_000_000_007)));
        Collections.shuffle(rows, new Random(k));
        var budget = new PlanningBudget(0, 1_000, 64L << 10, () -> false, System::nanoTime);
        try (var fit = CountLotFit.create(rows, 2, 8, budget)) {
            if (fit == null) throw new AssertionError("No fit");
            while (!fit.step()) {}
            if (!Arrays.equals(fit.proposal(), new BigInteger[]{valueOf(4), ONE}))
                throw new AssertionError("Exchange missed " + k);
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("Retained fit");
    }

    private static void imprecise(int bits) {
        // An exact quota between adjacent machine-representable numbers.
        // The fit may suggest the lower one. It cannot discard the true answer.
        var count = ONE.shiftLeft(bits).add(ONE);
        var budget = new PlanningBudget(0, 32_000, 1L << 20, () -> false, System::nanoTime);
        try (var mix = CountLotMix.create(2, 4, 4, budget)) {
            if (mix == null) throw new AssertionError("No mix");
            for (var v : List.of(ONE, ONE.negate())) {
                mix.begin(count.multiply(v));
                mix.term(0, v.negate());
                mix.end();
                mix.begin(v);
                mix.term(1, v.negate());
                mix.end();
            }
            while (!mix.step()) {}
            if (mix.solved() && !mix.count(0).equals(count)) {
                if (!mix.retry()) throw new AssertionError("Estimate prevented exact search");
                while (!mix.step()) {}
            }
            if (!mix.solved() || !mix.count(0).equals(count) || !mix.count(1).equals(ONE))
                throw new AssertionError("Lost exact solution " + bits);
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("Retained retry");
    }
}
