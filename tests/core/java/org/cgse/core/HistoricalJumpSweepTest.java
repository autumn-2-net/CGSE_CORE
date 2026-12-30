// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import static java.math.BigInteger.*;

/** The three 107719 sweep campaigns share the same first 610 models.
 * Evaluate every hinge independently, including both sides of integer breakpoints. */
public final class HistoricalJumpSweepTest {
    private static long comparisons, billed;
    private static int checked;

    private record Hinge(BigInteger residual, BigInteger coefficient, int weight, double scale) {
        BigInteger offset() {
            var numerator = residual.negate();
            var qr = numerator.divideAndRemainder(coefficient);
            return qr[1].signum() != 0 && numerator.signum() != coefficient.signum()
                    ? qr[0].subtract(ONE) : qr[0];
        }

        double delta(BigInteger step) {
            var after = residual.add(coefficient.multiply(step)).max(ZERO);
            return weight * (after.subtract(residual.max(ZERO)).doubleValue() / scale);
        }
    }

    private static double gain(List<Hinge> terms, BigInteger step) {
        double sum = 0;
        for (var term : terms) sum += term.delta(step);
        return sum;
    }

    private static void coordinate(CountJumpActivity point, int[] weights, int i) {
        var start = point.values[i];
        var low = point.lower[i];
        var high = point.upper[i];
        var terms = new ArrayList<Hinge>();
        var choices = new TreeSet<BigInteger>();
        choices.add(low);
        if (high != null) choices.add(high);
        choices.add(start.subtract(ONE));
        choices.add(start.add(ONE));
        for (int r = 0; r < point.rows.size(); r++) {
            var row = point.rows.get(r);
            var residual = row.upper().negate();
            var scale = ONE;
            for (var e : row.terms().entrySet()) {
                residual = residual.add(e.getValue().multiply(point.values[e.getKey()]));
                scale = scale.max(e.getValue().abs());
            }
            var term = new Hinge(residual, row.terms().get(i), weights[r], scale.doubleValue());
            terms.add(term);
            var at = start.add(term.offset());
            choices.add(at);
            choices.add(at.add(ONE));
        }
        double best = Double.POSITIVE_INFINITY;
        for (var value : choices) {
            if (value.equals(start) || value.compareTo(low) < 0 || high != null && value.compareTo(high) > 0) continue;
            comparisons += terms.size();
            best = Math.min(best, gain(terms, value.subtract(start)));
        }
        var target = point.target(i);
        if (target == null || target.equals(start) || target.compareTo(low) < 0 ||
                high != null && target.compareTo(high) > 0)
            throw new AssertionError("Outside domain at " + checked + " target=" + target);
        double tolerance = 1e-7 * (1 + Math.abs(best));
        if (!(Math.abs(point.gain(i) - best) <= tolerance &&
                Math.abs(gain(terms, target.subtract(start)) - best) <= tolerance))
            throw new AssertionError("Wrong weighted minimum at " + checked + " best=" + best + " got=" + point.gain(i));
        checked++;
    }

    private static void sample(Random random, int test, int degree, boolean lowMemory) {
        BigInteger[] lo = {ZERO, ZERO, ZERO};
        BigInteger[] hi = {test % 5 == 0 ? null : valueOf(1000), valueOf(1000), valueOf(1000)};
        var scale = test % 7 == 0 ? TEN.pow(80) : ONE;
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        for (int r = 0; r < degree; r++) {
            var terms = new TreeMap<Integer, BigInteger>();
            for (int i = 0; i < lo.length; i++) {
                int a = random.nextInt(40) - 20;
                terms.put(i, valueOf(a == 0 ? 1 : a).multiply(scale));
            }
            rows.add(new ExactLinearProgram.Constraint(terms, valueOf(random.nextInt(6001) - 3000).multiply(scale)));
        }
        var initial = new BigInteger[lo.length];
        for (int i = 0; i < initial.length; i++) initial[i] = valueOf(random.nextInt(1001));
        var weights = new int[degree];
        var b = new PlanningBudget(0, 1_000_000_000, 64L << 20, () -> false, () -> 0L);
        try (var point = new CountJumpActivity(rows, lo, hi, b, initial)) {
            while (point.indexing()) point.indexRow();
            for (int r = 0; r < degree; r++) {
                weights[r] = 1 + random.nextInt(30);
                for (int j = 1; j < weights[r]; j++) point.penalize(r);
            }
            long held = lowMemory ? b.availableBytes() : 0;
            if (held > 0) b.reserve(held);
            try {
                long start = b.searchWork();
                while (point.pendingScores()) point.refresh();
                billed += b.searchWork() - start;
                if (!Arrays.equals(initial, point.values)) throw new AssertionError("Pricing changed the point");
                for (int i = 0; i < lo.length; i++) coordinate(point, weights, i);
            } finally {
                b.release(held);
            }
        }
        if (b.reservedBytes() != 0) throw new AssertionError("Leak in weighted sweep");
    }

    private static void plateau(Random random, int test) {
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        var minimum = ZERO;
        for (int r = 0; r < 8 + test % 60; r++) {
            var a = valueOf(1 + random.nextInt(100));
            var rhs = TEN.pow(test % 2 == 0 ? 30 : 3).add(valueOf(random.nextInt(10000)));
            rows.add(new ExactLinearProgram.Constraint(Map.of(0, a.negate(), 1, valueOf(101 + random.nextInt(100))),
                    rhs.negate()));
            minimum = minimum.max(rhs.add(a).subtract(ONE).divide(a));
        }
        var b = new PlanningBudget(0, 10_000_000, 64L << 20, () -> false, () -> 0L);
        BigInteger[] low = {ZERO, ZERO}, high = {null, ZERO};
        var point = new CountJumpActivity(rows, low, high, b, null);
        try (var jump = new CountJump(point)) {
            while (point.indexing()) if (jump.step()) throw new AssertionError("Stopped during initialization");
            if (jump.step() || point.target(0) == null || point.target(0).compareTo(minimum) < 0)
                throw new AssertionError("Missed exact unbounded breakpoint at " + test);
            for (int steps = 0; steps < 4 * rows.size() && !jump.step(); steps++) {}
            var counts = jump.counts();
            if (counts == null || counts[0].compareTo(minimum) < 0) throw new AssertionError("Unpaid plateau");
            HistoricalCountAssertions.verify(rows, low, high, counts);
        }
        if (b.reservedBytes() != 0) throw new AssertionError("Unbounded sweep leak");
    }

    public static void main(String[] args) {
        var random = new Random(107719);
        for (int t = 0; t < 600; t++) sample(random, t, 8 + random.nextInt(120), t % 10 == 0);
        for (int t = 0; t < 10; t++) sample(random, t, 512, false);
        for (int t = 0; t < 500; t++) plateau(random, t);
        System.out.println("PASS coordinates=" + checked + " exhaustive row visits=" + comparisons +
                " pricing work=" + billed + " exact unbounded witnesses=500");
    }
}
