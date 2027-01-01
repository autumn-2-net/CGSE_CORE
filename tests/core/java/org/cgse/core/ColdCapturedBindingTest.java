// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;

import static org.cgse.core.CapturedRecipe.*;

/** Neither a new order nor an untrusted program may monopolize a turn
 * while materializing a wide fixed source. */
public final class ColdCapturedBindingTest {
    private static final int WIDTH = 2048;

    private static PlanningBudget budget() {
        return new PlanningBudget(0, 100_000, 100_000, 0, 16L << 20, () -> false, System::nanoTime);
    }

    private static void check(boolean valid, String what) {
        if (!valid) throw new AssertionError(what);
    }

    private static CapturedCatalog<String> catalog() {
        var raw = new Candidate<>(new Amount<>("raw", 1), null, false);
        var inputs = Collections.nCopies(WIDTH, new Input<>(1, List.of(raw), InputMode.MIXED));
        var row = new CapturedRecipe<>(inputs, List.of(new Amount<>("out", 1)), false, false);
        return new CapturedCatalog<>(List.of(new CapturedCatalog.Entry<>("make", "bench", row)));
    }

    private static GraphPlan<String> order(GraphPlan<String> previous, boolean cancel) {
        var b = budget();
        var c = catalog();
        var stock = Map.of("raw", (long) WIDTH);
        try (var work = c.begin("out", 1, stock, false, true, b).reuseCandidate(previous)) {
            boolean done;
            do {
                long start = b.serviceTicks();
                done = work.resume(null).finished();
                check(b.serviceTicks() - start < 16 * PlanningBudget.WORK_SCALE, "monolithic binding");
                if (cancel && b.compilationWork() > WIDTH + WIDTH / 2) b.cancel();
            } while (!done);
            var plan = work.result().plan();
            check(!cancel && plan.status().executable() && b.compilationWork() >= 2 * WIDTH && b.searchWork() > 0,
                    "unbilled decoding or validation");
            check(previous == null || previous.steps() == plan.steps() &&
                    previous.recipes().get("make#0") != plan.recipes().get("make#0"), "lost proposal or borrowed input");
            PlanVerifier.verify(plan);
            PlanVerifier.verifyRuntimeInventory(plan);
            return plan;
        } catch (CancellationException stopped) {
            check(cancel && b.compilationWork() < 2 * WIDTH, "late cancellation");
            return null;
        } finally {
            check(b.reservedBytes() == 0 && c.retainedCacheBytes() == 0, "unretired binding");
        }
    }

    private static void ports(int units) {
        var inputs = new ArrayList<Input<String>>();
        var outputs = new ArrayList<Amount<String>>();
        outputs.add(new Amount<>("raw", 0));
        outputs.add(new Amount<>("out", 2));
        outputs.add(new Amount<>("out", 3));
        for (int i = 0; i < WIDTH; i++) {
            var key = i % 2 == 0 ? "tool" : "raw";
            var port = new Candidate<>(new Amount<>(key, 2), "return" + i, i % 2 == 0, i % 2 == 0);
            inputs.add(new Input<>(3, List.of(port), InputMode.MIXED));
        }
        outputs.add(new Amount<>("tool", 1));
        var source = new CapturedRecipe<>(inputs, outputs, false, false);
        var b = budget();
        try (var reference = source.domain(b);
             var cursor = CapturedRecipeDomain.singleton(source, b)) {
            var expected = reference.bind(BigInteger.ZERO, "make#0", "bench");
            var binding = cursor.new FixedBinding("make#0", "bench");
            var result = new ArrayList<GraphRecipe<String>>();
            long start = b.compilationWork();
            do {
                long mark = b.serviceTicks();
                CountFrontierChecks.visit(b, units, () -> {
                    var row = binding.step();
                    return row != null && result.add(row);
                });
                check(b.serviceTicks() - mark <= (units + 1L) * PlanningBudget.WORK_SCALE, "missed turn");
            } while (result.isEmpty());
            var row = result.get(0);
            check(b.compilationWork() - start >= 2 * WIDTH && row.equals(expected) &&
                    row.inputs().equals(Map.of("tool", WIDTH * 3L, "raw", WIDTH * 3L)) &&
                    row.configurationInputs().equals(Map.of("tool", WIDTH * 3L)) &&
                    row.reusableInputs().equals(row.configurationInputs()) &&
                    row.executionOutputs().get("out") == 5L && row.executionOutputs().get("tool") == 1L &&
                    row.executionOutputs().get("return0") == 3L &&
                    new ArrayList<>(row.executionOutputs().entrySet()).equals(new ArrayList<>(expected.executionOutputs().entrySet())) &&
                    row.hasInputReturns() && row.productiveReturn(), "changed returns, slots or dispatch order");
            try { row.slots().clear(); throw new AssertionError("mutable slots"); } catch (UnsupportedOperationException ok) {}
            try { row.outputs().clear(); throw new AssertionError("mutable products"); } catch (UnsupportedOperationException ok) {}
        }
        check(b.reservedBytes() == 0, "unretired domain");
    }

    private static void invalid(long copies, long amount, Class<? extends RuntimeException> expected) {
        var input = new Input<>(copies, List.of(new Candidate<>(new Amount<>("raw", amount), null, false)));
        var source = new CapturedRecipe<>(List.of(input), List.of(new Amount<>("out", 1)), false, false);
        var b = budget();
        try (var cursor = CapturedRecipeDomain.singleton(source, b)) {
            var binding = cursor.new FixedBinding("make#0", "bench");
            while (binding.step() == null) {}
            throw new AssertionError("invalid input accepted");
        } catch (RuntimeException invalid) {
            if (!expected.isInstance(invalid)) throw invalid;
        }
        check(b.reservedBytes() == 0, "leaked invalid binding");
    }

    private static void snapshot() {
        var slots = new ArrayList<>(List.of(new GraphRecipe.Slot<>("tool", 2, 0, true, true)));
        var outputs = new LinkedHashMap<>(Map.of("out", 1L, "tool", 2L));
        var row = new GraphRecipe<>("r", "original", slots, outputs);
        for (var invalid : List.of(Map.of("out", 1L), Map.of("tool", 1L, "out", 1L),
                Map.of("tool", 2L), Map.of("out", -1L, "tool", 3L))) {
            try {
                new GraphRecipe<>("r", "invalid", slots, invalid);
                throw new AssertionError("accepted " + invalid);
            } catch (IllegalArgumentException rejected) {}
        }
        slots.clear();
        outputs.clear();
        check(row.slots().size() == 1 && row.inputs().equals(Map.of("tool", 2L)) &&
                row.executionOutputs().equals(Map.of("out", 1L)) && row.outputs().size() == 2 &&
                row.hasInputReturns() && !row.productiveReturn(), "lost public snapshot or reusable balance");
    }

    public static void main(String[] args) {
        snapshot();
        var proposal = order(null, false);
        order(proposal, false);
        order(null, true);
        order(proposal, true);
        ports(1);
        ports(17);
        invalid(0, 1, IllegalArgumentException.class);
        invalid(2, Long.MAX_VALUE, ArithmeticException.class);
    }
}
