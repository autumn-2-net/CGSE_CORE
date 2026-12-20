// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;

/** Compare a shared program to a recursive expansion of the small test DAG, never its run counts. */
public final class PlanProgramFoldTest {
    private final Map<String, GraphRecipe<Integer>> recipes = new LinkedHashMap<>();
    private final Map<String, BigInteger> counts = new LinkedHashMap<>();
    private final SplittableRandom random = new SplittableRandom(7736539);

    private long amount() {
        return random.nextInt(5) == 0 ? Long.MAX_VALUE : random.nextInt(5);
    }

    private SequenceSummary<Integer> reference(PlanStep node, BigInteger factor) {
        if (node instanceof PlanStep.Batch batch) {
            var n = factor.multiply(BigInteger.valueOf(batch.runs()));
            if (n.signum() > 0) counts.merge(batch.recipe(), n, BigInteger::add);
            return SequenceSummary.recipe(recipes.get(batch.recipe())).repeat(batch.runs());
        }
        if (node instanceof PlanStep.Repeat repeat)
            return reference(repeat.body(), factor.multiply(BigInteger.valueOf(repeat.times()))).repeat(repeat.times());
        var result = SequenceSummary.<Integer>empty();
        for (var child : ((PlanStep.Sequence) node).children())
            result = result.then(reference(child, factor));
        return result;
    }

    private void check(PlanStep step) {
        counts.clear();
        var expected = reference(step, BigInteger.ONE);
        var actual = SequenceSummary.of(step, recipes);
        if (!actual.equals(expected) || !List.copyOf(actual.keys()).equals(List.copyOf(expected.keys())))
            throw new AssertionError(actual + " != " + expected);
        var got = PlanCountComputation.of(step);
        if (!counts.equals(got) || !List.copyOf(got.keySet()).equals(List.copyOf(counts.keySet())))
            throw new AssertionError(got + " != " + counts);
    }

    private void run() {
        var all = new ArrayList<PlanStep>();
        for (int i = 0; i < 32; i++) {
            String id = "p" + i;
            var inputs = new ArrayList<GraphRecipe.Slot<Integer>>();
            var outputs = new LinkedHashMap<Integer, Long>();
            for (int j = 0; j < 4; j++) {
                long in = amount();
                if (in > 0) inputs.add(new GraphRecipe.Slot<>(j, in, inputs.size()));
                long out = amount();
                if (out > 0) outputs.put(j, out);
            }
            outputs.put(4, 1L);
            recipes.put(id, new GraphRecipe<>(id, id, inputs, outputs));
            all.add(new PlanStep.Batch(id, amount()));
        }
        for (var leaf : all) check(leaf);
        for (int i = 0; i < 512; i++) {
            var steps = new ArrayList<>(all);
            for (int j = 0; j < 16; j++) {
                var left = steps.get(random.nextInt(steps.size()));
                var right = steps.get(random.nextInt(steps.size()));
                steps.add(new PlanStep.Sequence(List.of(new PlanStep.Repeat(left, amount()), right, left)));
            }
            check(new PlanStep.Sequence(steps));
        }
        try {
            SequenceSummary.of(new PlanStep.Sequence(List.of(new PlanStep.Batch("unknown", 0))), recipes);
            throw new AssertionError("unknown empty batch accepted");
        } catch (IllegalArgumentException expected) {
            if (!expected.getMessage().contains("unknown")) throw expected;
        }
    }

    public static void main(String[] args) {
        new PlanProgramFoldTest().run();
        System.out.println("Plan program folds passed");
    }
}
