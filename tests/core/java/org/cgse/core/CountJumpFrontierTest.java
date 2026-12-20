// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.lang.reflect.*;
import java.math.BigInteger;
import java.util.*;

import static java.math.BigInteger.*;

/** Compare the incremental single-flip frontier to a fresh scan of the original rows. */
public final class CountJumpFrontierTest {
    private static Object read(Object instance, String name) throws Exception {
        Field f = instance.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return f.get(instance);
    }

    private static double[] oracle(List<ExactLinearProgram.Constraint> rows, BigInteger[] point,
                                   BigInteger[] low, double[] weights) {
        double[] costs = new double[point.length];
        for (int r = 0; r < rows.size(); r++) {
            var row = rows.get(r);
            BigInteger old = row.upper().negate(), scale = ONE;
            for (var item : row.terms().entrySet()) {
                scale = scale.max(item.getValue().abs());
                old = old.add(item.getValue().multiply(point[item.getKey()]));
            }
            for (var entry : row.terms().entrySet()) {
                int j = entry.getKey();
                var moved = point[j].equals(low[j]) ? old.add(entry.getValue()) : old.subtract(entry.getValue());
                double gain = moved.max(ZERO).subtract(old.max(ZERO)).doubleValue() / scale.doubleValue();
                costs[j] += gain * weights[r];
            }
        }
        return costs;
    }

    private static int run(Random rng, int sample) throws Exception {
        int n = 129 + rng.nextInt(50);
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        var low = new BigInteger[n];
        var high = new BigInteger[n];
        var initial = new BigInteger[n];
        for (int i = 0; i < n; i++) {
            low[i] = valueOf(rng.nextInt(8) - 4);
            if (sample % 3 == 0) low[i] = low[i].shiftLeft(96);
            high[i] = low[i].add(ONE);
            initial[i] = rng.nextBoolean() ? low[i] : high[i];
        }
        for (int r = 0; r < n; r++) {
            int len = (r == 0 && sample % 4 != 0) ? n : 5;
            var terms = new LinkedHashMap<Integer, BigInteger>();
            var rhs = valueOf(rng.nextInt(17) - 8);
            var multiplier = (r + sample) % 2 == 0 ? ONE : ONE.shiftLeft(92);
            for (int j = 0; j < len; j++) {
                int id = (r + j) % n;
                var a = multiplier.multiply(valueOf(rng.nextBoolean() ? 1 + rng.nextInt(10) : -1 - rng.nextInt(10)));
                terms.put(id, a);
                rhs = rhs.add(a.multiply(low[id]));
            }
            rows.add(new ExactLinearProgram.Constraint(terms, rhs));
        }
        // Include residuals much wider than their coefficients.
        rows.add(new ExactLinearProgram.Constraint(Map.of(0, TWO), ONE.shiftLeft(150).negate()));
        var b = new PlanningBudget(0, 2_000_000, 2_000_000, 8192, 16L << 20, () -> false, System::nanoTime, true);
        int checked = 0;
        try (var jump = new CountJump(rows, low, high, b, 4096, initial).retained()) {
            while ((int) read(jump, "initialized") < rows.size()) {
                if (jump.step()) {
                    if (!jump.paused()) throw new AssertionError("initial coverage");
                    jump.resume(4096);
                }
            }
            var frontier = read(jump, "frontier");
            if (frontier == null) throw new AssertionError("missing binary frontier");
            Method set = frontier.getClass().getDeclaredMethod("candidates");
            Method score = frontier.getClass().getDeclaredMethod("combinedScore", int.class);
            set.setAccessible(true);
            score.setAccessible(true);
            var dirty = (BitSet) read(jump, "dirty");
            var point = (BigInteger[]) read(jump, "values");
            var weights = (double[]) read(jump, "weights");
            var movable = (BitSet) read(jump, "movable");
            for (int event = 0; event < 2000 && checked < 48; event++) {
                if (dirty.isEmpty()) {
                    var all = oracle(rows, point, low, weights);
                    var actual = (BitSet) set.invoke(frontier);
                    for (int i = 0; i < n; i++) {
                        if (all[i] < -1e-10 && !actual.get(i)) throw new AssertionError("lost flip " + i);
                        if (movable.get(i) && Math.abs(all[i] - (double) score.invoke(frontier, i)) > 1e-10)
                            throw new AssertionError("wrong gain " + i);
                    }
                    checked++;
                }
                if (jump.step()) {
                    if (!jump.paused()) throw new AssertionError("unexpected termination");
                    jump.resume(4096);
                }
            }
        }
        if (b.reservedBytes() != 0 || checked < 48) throw new AssertionError("coverage or memory");
        return checked;
    }

    private static void fairness() {
        var policy = new CountPortfolioPolicy();
        var near = policy.add(10);
        var proving = policy.add(20);
        policy.selected(near);
        policy.feedback(near, 100, 5);
        if (policy.select(near) != proving) throw new AssertionError("skipped first visit");
        policy.selected(proving);
        policy.feedback(proving, 4000, 0);
        for (int i = 0; i < 3; i++) {
            if (policy.select(near) != near) throw new AssertionError("lost improving walk");
            policy.selected(near);
            policy.feedback(near, 4000, 1);
        }
        if (policy.select(near) != proving) throw new AssertionError("bypassed aging");
        proving.retired = true;
        if (policy.select(proving) != near) throw new AssertionError("resurrected retired arm");
    }

    public static void main(String[] args) throws Exception {
        fairness();
        var rng = new Random(2203401);
        int count = 0;
        for (int i = 0; i < 32; i++) count += run(rng, i);
        System.out.println("CountJumpFrontierTest PASS " + count + " full scans");
    }
}
