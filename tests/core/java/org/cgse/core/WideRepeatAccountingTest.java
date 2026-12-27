// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import static java.math.BigInteger.*;

/** Exercise long-opcode replay independently of arithmetic annotations. */
public final class WideRepeatAccountingTest {
    private static final BigInteger M = valueOf(Long.MAX_VALUE);
    private static final BigInteger THREE = valueOf(3);

    private static PlanStep copy(PlanStep step) {
        if (step instanceof PlanStep.Batch b) return new PlanStep.Batch(b.recipe(), b.runs());
        if (step instanceof PlanStep.Repeat r) return new PlanStep.Repeat(copy(r.body()), r.times());
        var next = new ArrayList<PlanStep>();
        for (var child : ((PlanStep.Sequence) step).children()) next.add(copy(child));
        return new PlanStep.Sequence(next);
    }

    // Rank/select oracle for the physical word x x y y y x.
    private static void ranks(JitRunPositions index, String id, BigInteger total, BigInteger own, BigInteger other) {
        var remaining = total.subtract(own);
        for (var rank : List.of(ZERO, remaining.shiftRight(1), remaining.subtract(ONE))) {
            var initial = own.add(rank);
            var qr = initial.divideAndRemainder(THREE);
            int slot = qr[1].intValueExact();
            int offset = id.equals("y") ? 2 + slot : slot == 2 ? 5 : slot;
            var original = qr[0].multiply(valueOf(6)).add(valueOf(offset));
            var expected = original.subtract(own).subtract(other.min(original.subtract(initial)));
            if (!expected.equals(index.position(id, rank)) || !rank.equals(index.before(id, expected)))
                throw new AssertionError("wrong surviving position of " + id);
        }
    }

    private static void check(PlanStep step, BigInteger total, BigInteger x, BigInteger y) {
        var budget = new PlanningBudget(0, 1000000, () -> false);
        var fold = new PlanCountComputation(step);
        while (!fold.step(budget)) { /* resume from the next slice */ }
        var expected = Map.of("x", total.subtract(x), "y", total.subtract(y));
        if (!expected.equals(fold.result())) throw new AssertionError("wrong remaining totals");
        var index = new JitRunPositions(step, expected.keySet());
        ranks(index, "x", total, x, y);
        ranks(index, "y", total, y, x);
    }

    private static void exercise(BigInteger n) {
        PlanStep word = new PlanStep.Sequence(List.of(new PlanStep.Batch("x", 2),
                new PlanStep.Repeat(new PlanStep.Batch("y", 1), 3), new PlanStep.Batch("x", 1)));
        var scaled = PlanStep.repeat(word, n);
        PlanStep shared = new PlanStep.Sequence(List.of(new PlanStep.Repeat(scaled, 0), scaled,
                new PlanStep.Repeat(scaled, 3), word, scaled));
        var total = n.multiply(valueOf(5)).add(ONE).multiply(THREE);
        for (var step : List.of(shared, copy(shared))) {
            check(step, total, ZERO, ZERO);
            var x = total.subtract(n);
            var y = n.add(ONE);
            var rest = JitResidualWord.remove(step, Map.of("x", x, "y", y));
            check(rest, total, x, y);
            var second = JitResidualWord.remove(rest, Map.of("x", ONE, "y", n));
            check(second, total, x.add(ONE), y.add(n));
            check(copy(second), total, x.add(ONE), y.add(n));
        }
    }

    // Several parents reach the middle of a product. Summing the
    // incoming weights must happen before multiplying the common suffix.
    private static void sharedTower() {
        PlanStep child = new PlanStep.Sequence(List.of(new PlanStep.Batch("x", 3), new PlanStep.Batch("y", 1)));
        var calls = new ArrayList<PlanStep>();
        var copies = ONE;
        var total = ZERO;
        for (int i = 0; i < 191; i++) {
            long factor = Long.MAX_VALUE - i;
            child = new PlanStep.Repeat(child, factor);
            copies = copies.multiply(valueOf(factor));
            if (i == 73 || i == 121 || i == 190) {
                calls.add(child);
                total = total.add(i == 73 ? copies.shiftLeft(1) : copies);
            }
        }
        calls.add(calls.get(0));
        calls.add(new PlanStep.Repeat(child, 0));
        var expected = Map.of("x", total.multiply(THREE), "y", total);
        for (int i = 0; i < calls.size(); i++) {
            var fold = new PlanCountComputation(new PlanStep.Sequence(calls));
            var budget = new PlanningBudget(0, 1000000, () -> false);
            while (!fold.step(budget)) { /* carries may straddle a slice */ }
            if (!expected.equals(fold.result())) throw new AssertionError("wrong shared weights");
            Collections.rotate(calls, 1);
        }
    }

    public static void main(String[] args) {
        sharedTower();
        for (var n : List.of(M, M.add(ONE), M.pow(2), M.pow(3).subtract(ONE), M.pow(8).add(TEN)))
            exercise(n);
        var random = new Random(24370487);
        for (int i = 0; i < 32; i++) exercise(new BigInteger(64 + 31 * i, random).add(M));
    }
}
