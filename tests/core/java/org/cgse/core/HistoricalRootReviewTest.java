// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicInteger;

import static java.math.BigInteger.*;
import static org.cgse.core.HistoricalCountAssertions.verify;

/** RootReviewProbe. Inverse coordinates, resource ownership and physical firing multiplicities. */
public final class HistoricalRootReviewTest {
    private static final List<ExactLinearProgram.Constraint> ROWS = List.of(
            new ExactLinearProgram.Constraint(Map.of(0, ONE.negate(), 1, TWO.negate()), valueOf(-3)));
    private static final BigInteger[] LOW = {ZERO, ZERO};
    private static final BigInteger[] HIGH = {TWO, null};
    private static final ExactRational[] POINT = {ExactRational.ZERO, new ExactRational(valueOf(3), TWO)};

    private static void released(PlanningBudget budget) {
        if (budget.reservedBytes() != 0) throw new AssertionError("leaked " + budget.reservedBytes());
    }

    private static PlanningBudget budget(long bytes) {
        return new PlanningBudget(0, 1_000_000, bytes, () -> false, System::nanoTime);
    }

    private static void cleanup() {
        int stopped = 0;
        for (int cutoff : new int[]{1, 2, 4, 8, 16, 32, 64}) {
            var calls = new AtomicInteger();
            var b = new PlanningBudget(0, 1_000_000, 64L << 20,
                    () -> calls.incrementAndGet() > cutoff, System::nanoTime);
            try (var dive = new CountDiving(ROWS, LOW, HIGH, POINT, b)) {
                while (!dive.step()) {}
                if (dive.counts() != null) verify(ROWS, LOW, HIGH, dive.counts());
            } catch (CancellationException expected) { stopped++; }
            released(b);
        }
        if (stopped == 0) throw new AssertionError("no cancellation");
        var b = budget(64L << 20);
        try (var dive = new CountDiving(ROWS, LOW, HIGH, POINT, b)) {
            dive.step();
            Thread.currentThread().interrupt();
            try {
                dive.step();
                throw new AssertionError("interrupt ignored");
            } catch (CancellationException expected) {
            } finally { Thread.interrupted(); }
        }
        released(b);
        for (long memory : new long[]{1, 1024, 2048, 4096, 8192, 65536}) {
            b = budget(memory);
            try (var dive = new CountDiving(ROWS, LOW, HIGH, POINT, b)) {
                while (!dive.step()) {}
                if (dive.counts() != null) verify(ROWS, LOW, HIGH, dive.counts());
            }
            released(b);
        }
    }

    private static void inverse() {
        var rows = List.of(new ExactLinearProgram.Constraint(Map.of(0, ONE, 1, TWO.negate()), ONE),
                new ExactLinearProgram.Constraint(Map.of(0, ONE.negate(), 1, TWO), ONE.negate()),
                new ExactLinearProgram.Constraint(Map.of(0, ONE.negate(), 1, ONE.negate()), valueOf(-5)));
        var budget = new PlanningBudget(0, 2_000_000, 64L << 20, () -> false, System::nanoTime);
        var high = new BigInteger[2];
        try (var reduction = new CountReduction(rows, LOW, high, budget)) {
            while (!reduction.step()) {}
            var point = new ExactRational[reduction.variables()];
            Arrays.fill(point, new ExactRational(valueOf(7), TWO));
            try (var dive = new CountDiving(reduction.rows(), reduction.lower(), reduction.upper(), point, budget)) {
                while (!dive.step()) {}
                if (dive.counts() == null) throw new AssertionError("missing reduced dive");
                BigInteger[] original = reduction.expand(dive.counts());
                verify(rows, LOW, high, original);
                if (!original[0].equals(original[1].multiply(TWO).add(ONE)))
                    throw new AssertionError("affine offset mismatch");
            }
        }
        released(budget);
    }

    static GraphRecipe<String> recipe(String id, String input, long used, String output, long made) {
        return new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>(input, used)), Map.of(output, made));
    }

    private static void macros() {
        long[][] rates = {{2, 3, 5, 7}, {1, Long.MAX_VALUE, Long.MAX_VALUE - 1, 1},
                {Long.MAX_VALUE, 1, 2, 1}, {2, 4, 3, 6}, {3, 1, 7, 2}};
        for (var rate : rates) {
            var originals = new LinkedHashMap<String, GraphRecipe<String>>();
            originals.put("r0", recipe("r0", "A", rate[0], "B", rate[1]));
            originals.put("r1", recipe("r1", "B", rate[2], "C", rate[3]));
            var budget = budget(64L << 20);
            try (var macro = new LinearMacroCompilation<>(originals, "C", Set.of(), budget)) {
                while (!macro.step()) {}
                if (!macro.recipes().entrySet().containsAll(originals.entrySet()))
                    throw new AssertionError("original routes removed");
                var gcd = valueOf(rate[1]).gcd(valueOf(rate[2]));
                var first = valueOf(rate[2]).divide(gcd);
                var second = valueOf(rate[1]).divide(gcd);
                boolean fits = first.multiply(valueOf(rate[0])).bitLength() <= 63 &&
                        second.multiply(valueOf(rate[3])).bitLength() <= 63;
                if (macro.recipes().size() != (fits ? 3 : 2)) throw new AssertionError("ratio representability");
                for (var entry : macro.recipes().entrySet()) {
                    if (originals.containsKey(entry.getKey())) continue;
                    for (long runs : new long[]{1, 2, Long.MAX_VALUE}) {
                        var expanded = macro.expand(new PlanStep.Batch(entry.getKey(), runs));
                        var summary = SequenceSummary.of(expanded, originals);
                        var expected = SequenceSummary.recipe(entry.getValue()).repeat(runs);
                        for (String key : List.of("A", "B", "C")) {
                            if (!summary.delta(key).equals(expected.delta(key)) ||
                                    !summary.required(key).equals(expected.required(key)))
                                throw new AssertionError("prefix or delta mismatch " + key);
                        }
                        var counts = Map.of("r0", first.multiply(valueOf(runs)), "r1", second.multiply(valueOf(runs)));
                        if (!PlanCountComputation.of(expanded).equals(counts))
                            throw new AssertionError("inverse multiplicity");
                    }
                }
            }
            released(budget);
        }
        var loop = Map.of("a", recipe("a", "A", 2, "B", 3), "b", recipe("b", "B", 3, "A", 2));
        var budget = new PlanningBudget(0, 100_000, () -> false);
        try (var macro = new LinearMacroCompilation<>(loop, "A", Set.of(), budget)) {
            while (!macro.step()) {}
            if (!macro.recipes().equals(loop)) throw new AssertionError("cycle contracted");
        }
        released(budget);
    }

    public static void main(String[] args) {
        cleanup();
        inverse();
        macros();
        System.out.println("Diving cancellation, shifted unbounded inverse, exact ratio chains and cyclic rejection passed");
    }
}
