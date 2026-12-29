// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** Compare exact reachability for one token, both support directions, and interrupted LP work. */
public final class ContinuousCoverabilityTest {
    private static PlanningBudget budget(long limit) {
        return new PlanningBudget(0, limit, limit, 8192, 16L << 20, () -> false, System::nanoTime);
    }

    private static void check(Map<String, Long> stock, ContinuousCoverability.Result expected) {
        var loop = new GraphRecipe<>("loop", "loop",
                List.of(new GraphRecipe.Slot<>("A", 1), new GraphRecipe.Slot<>("fuel", 1)),
                Map.of("B", 1L, "T", 1L));
        var back = new GraphRecipe<>("back", "back",
                List.of(new GraphRecipe.Slot<>("B", 1)), Map.of("A", 1L));
        var owner = budget(100_000);
        try (var model = RecipeCountModel.forShell(List.of(loop, back), Map.of("T", BigInteger.TWO),
                stock, Set.of(), owner)) {
            for (long limit : new long[]{1, 2, 4, 8, 16, 32, 64, 128, 256, 512, 100_000}) {
                var b = budget(limit);
                try (var probe = new ContinuousCoverability<>(model, b, null)) {
                    while (!probe.step()) {}
                    if (probe.result() != expected && (limit == 100_000 ||
                            probe.result() != ContinuousCoverability.Result.UNKNOWN))
                        throw new AssertionError("Unexpected " + probe.result() + " at " + limit);
                } catch (PlanningBudget.Exhausted exhausted) {
                    if (exhausted.limit() != PlanningBudget.Limit.SEARCH_LIMIT || limit == 100_000)
                        throw exhausted;
                } finally {
                    if (b.reservedBytes() != 0)
                        throw new AssertionError("Leaked " + b.reservedBytes() + " bytes at " + limit);
                }
            }
        }
        if (owner.reservedBytes() != 0) throw new AssertionError("Model leak");
    }

    private static GraphRecipe<String> edge(int i, String from, String to) {
        return new GraphRecipe<>("r" + i, "r" + i, List.of(new GraphRecipe.Slot<>(from, 1)), Map.of(to, 1L));
    }

    private static long check(List<GraphRecipe<String>> rows, String source, String goal, int ticket,
                              ContinuousCoverability.Result expected) {
        return check(rows, source, goal, ticket, expected, null);
    }

    private static long check(List<GraphRecipe<String>> rows, String source, String goal, int ticket,
                              ContinuousCoverability.Result expected, ExactRational[] counts) {
        var b = budget(2_000_000);
        try (var model = RecipeCountModel.forShell(rows, Map.of(goal, BigInteger.ONE),
                source == null ? Map.of() : Map.of(source, 1L), Set.of(), b);
             var probe = new ContinuousCoverability<>(model, b, counts)) {
            if (ticket == 0) while (!probe.step()) {}
            else CountFrontierChecks.finish(b, ticket, probe::step);
            if (probe.result() != expected)
                throw new AssertionError(source + " to " + goal + " expected " + expected + ", got " + probe.result());
        }
        if (b.reservedBytes() != 0) throw new AssertionError("Support leaked");
        return b.searchTicks();
    }

    // One conserved token can cover a place iff a directed path reaches it.
    // Enumerate the directed edge subsets, seed sites and target sites.
    private static void oneToken() {
        for (int mask = 0; mask < 64; mask++) {
            var rows = new ArrayList<GraphRecipe<String>>();
            boolean[][] reachable = new boolean[3][3];
            int bit = 0;
            for (int i = 0; i < 3; i++) for (int j = 0; j < 3; j++) {
                if (i == j) reachable[i][j] = true;
                else if ((mask & 1 << bit++) != 0) {
                    reachable[i][j] = true;
                    rows.add(edge(bit, "k" + i, "k" + j));
                }
            }
            for (int k = 0; k < 3; k++) for (int i = 0; i < 3; i++) for (int j = 0; j < 3; j++)
                reachable[i][j] |= reachable[i][k] && reachable[k][j];
            for (int i = 0; i < 3; i++) for (int j = 0; j < 3; j++)
                check(rows, "k" + i, "k" + j, 0, reachable[i][j] ?
                        ContinuousCoverability.Result.POSSIBLE : ContinuousCoverability.Result.BLOCKED);
        }
    }

    private static void wide(boolean parallel) {
        var rows = new ArrayList<GraphRecipe<String>>();
        for (int i = 0; i < 65; i++) rows.add(edge(i, parallel ? "k0" : "k" + i,
                parallel ? "k65" : "k" + (i + 1)));
        var possible = ContinuousCoverability.Result.POSSIBLE;
        long whole = check(rows, "k0", "k65", 0, possible);
        for (int ticket : new int[]{1, 17, 64})
            if (whole != check(rows, "k0", "k65", ticket, possible)) throw new AssertionError("Repeated support work");
        check(rows, null, "k65", 0, ContinuousCoverability.Result.BLOCKED);
    }

    private static void requireOtherPoint() {
        // The first producer can satisfy the state equation without a seed.
        // Its support cannot fire. A second, reachable support still suffices.
        var loop = new GraphRecipe<>("loop", "loop", List.of(new GraphRecipe.Slot<>("A", 1)), Map.of("A", 1L, "T", 1L));
        var input = edge(2, "B", "T");
        for (var rows : List.of(List.of(loop, input), List.of(input, loop))) {
            check(rows, "B", "T", 1, ContinuousCoverability.Result.POSSIBLE);
            check(rows, null, "T", 1, ContinuousCoverability.Result.BLOCKED);
            var point = new ExactRational[]{ExactRational.ZERO, ExactRational.ZERO};
            point[rows.indexOf(loop)] = ExactRational.ONE;
            check(rows, "B", "T", 1, ContinuousCoverability.Result.POSSIBLE, point);
            check(rows, null, "T", 1, ContinuousCoverability.Result.BLOCKED, point);
            point[rows.indexOf(loop)] = ExactRational.ZERO;
            point[rows.indexOf(input)] = ExactRational.ONE;
            check(rows, null, "T", 1, ContinuousCoverability.Result.BLOCKED, point);
        }
    }

    private static void reusable() {
        // A logical return of a reusable configuration cannot create a token
        // for an independent consumer, even if the input debit is relaxed.
        var use = new GraphRecipe<>("use", "use",
                List.of(new GraphRecipe.Slot<>("C", 1, 0, true, true)), Map.of("C", 1L, "P", 1L));
        var finish = new GraphRecipe<>("finish", "finish",
                List.of(new GraphRecipe.Slot<>("C", 1), new GraphRecipe.Slot<>("P", 1)), Map.of("T", 1L));
        check(List.of(use, finish), null, "T", 1, ContinuousCoverability.Result.BLOCKED);
        check(List.of(use, finish), "C", "T", 1, ContinuousCoverability.Result.POSSIBLE);
    }

    private static void external() {
        var b = budget(100_000);
        try (var model = RecipeCountModel.forShell(List.of(edge(0, "B", "T")),
                Map.of("T", BigInteger.ONE), Map.of(), Set.of("B"), b)) {
            long held = b.availableBytes();
            b.reserve(held);
            try (var probe = new ContinuousCoverability<>(model, b, null)) {
                if (!probe.step() || probe.result() != ContinuousCoverability.Result.UNKNOWN)
                    throw new AssertionError("A refused workspace proves nothing");
            } finally {
                b.release(held);
            }
            try (var probe = new ContinuousCoverability<>(model, b, null)) {
                while (!probe.step()) {}
                if (probe.result() != ContinuousCoverability.Result.POSSIBLE)
                    throw new AssertionError("External source missing");
            }
        }
        if (b.reservedBytes() != 0) throw new AssertionError("External support leaked");
    }

    public static void main(String[] args) {
        external();
        reusable();
        oneToken();
        wide(true);
        wide(false);
        requireOtherPoint();
        check(Map.of("fuel", 2L), ContinuousCoverability.Result.BLOCKED);
        check(Map.of("fuel", 2L, "B", 1L), ContinuousCoverability.Result.POSSIBLE);
        check(Map.of("fuel", 1L, "A", 1L), ContinuousCoverability.Result.BLOCKED);
    }
}
