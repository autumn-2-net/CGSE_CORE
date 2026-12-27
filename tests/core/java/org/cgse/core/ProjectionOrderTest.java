// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.*;
import static org.cgse.core.CapturedRecipe.*;

/** A common fuel row changes after every step of a chain stored in the reverse of demand order. */
public final class ProjectionOrderTest {
    private static final int FUEL = 0;
    private static final Map<Integer,BigInteger> BILL = Map.of(FUEL, BigInteger.ONE);

    private static Input<Integer> take(int key, int count) {
        return new Input<>(1, List.of(new Candidate<>(new Amount<>(key, count), null, false)), InputMode.INDIVISIBLE);
    }

    private record Instance(List<CapturedBounds.Rule<Integer>> rules, int goal, long fuel) {
        CapturedBounds.Order<Integer> request(boolean enough) {
            return new CapturedBounds.Order<>(goal, 1, Map.of(FUEL, fuel - (enough ? 0 : 1)), Set.of(), Map.of(), true);
        }
    }

    private static Instance chain(int count, long seed, boolean extra) {
        var rules = new ArrayList<CapturedBounds.Rule<Integer>>();
        long fuel = 0;
        var random = new Random(Math.abs(seed));
        for (int i = 1; i <= count; i++) {
            int n = 1 + random.nextInt(7);
            fuel += n;
            var inputs = new ArrayList<>(List.of(take(FUEL, n)));
            if (i > 1) inputs.add(take(i - 1, 1));
            rules.add(new CapturedBounds.Rule<>(inputs, List.of(new Amount<>(i, 1)), false));
        }
        if (seed > 0) Collections.shuffle(rules, random);
        if (extra) rules.add(new CapturedBounds.Rule<>(List.of(take(FUEL, 1)), List.of(new Amount<>(count, 1)), false));
        return new Instance(rules, count, fuel);
    }

    private static CapturedCountProjection<Integer> model(Instance instance, boolean enough, boolean index, boolean deny, long[] stats) {
        long[] reservations = {0};
        var model = new CapturedCountProjection<>(instance.request(enough), w -> stats[0] += w, bytes -> {
            if (deny && reservations[0]++ >= instance.rules.size()) return false;
            stats[1] += bytes;
            return true;
        }, true);
        for (var rule : instance.rules) if (!model.add(rule)) throw new AssertionError("admit");
        model.seal();
        if (index) model.index();
        return model;
    }

    private static boolean replay(Instance instance, boolean enough, List<Integer> proof) {
        var detached = model(instance, enough, false, false, new long[2]);
        return detached.new Check(BILL, FUEL, null).verifies(proof);
    }

    private record Trace(List<Integer> rows, boolean blocked, long work, long retained) {}
    private static Trace check(Instance instance, boolean enough, boolean deny, ExecutorService worker) throws Exception {
        long[] stats = {0, 0};
        var question = model(instance, enough, true, deny, stats).new Check(BILL, FUEL, null);
        var proof = new ArrayList<Integer>();
        for (int n = 0; ; n++) {
            boolean done = worker != null && n % 2 != 0 ? worker.submit(question::step).get() : question.step();
            if (question.tightening || question.blocked) proof.add(question.rowIndex);
            if (done) return new Trace(proof, question.blocked, stats[0], stats[1]);
        }
    }

    public static void main(String[] args) throws Exception {
        var worker = Executors.newSingleThreadExecutor();
        try {
            var fixed = chain(96, 0, false);
            var a = check(fixed, false, false, null);
            var b = check(fixed, false, true, null);
            if (!a.blocked || !b.blocked || !a.equals(check(fixed, false, false, worker))) throw new AssertionError("resume");
            if (!replay(fixed, false, a.rows) || !replay(fixed, false, b.rows)) throw new AssertionError("trace");
            if (replay(fixed, true, a.rows) || replay(chain(96, 0, true), false, a.rows) ||
                    replay(fixed, false, a.rows.subList(0, a.rows.size() - 1))) throw new AssertionError("scope");
            if (a.retained <= b.retained || a.work >= b.work) throw new AssertionError("fixed chain "+a+" vs "+b);
            for (int i = 0; i < 96; i++) {
                var instance = chain(16+i, i, false);
                var shortOne = check(instance, false, false, null);
                // Induction forces all rules at least once. In that order they need exactly fuel units.
                if (!shortOne.blocked || !replay(instance, false, shortOne.rows)) throw new AssertionError("unproved "+i);
                if (check(instance, true, false, null).blocked || check(chain(16+i, i, true), false, false, null).blocked)
                    throw new AssertionError("false rejection "+i);
                if (shortOne.work <= 0) throw new AssertionError("unmetered "+i);
            }
        } finally {
            worker.shutdownNow();
        }
    }
}
