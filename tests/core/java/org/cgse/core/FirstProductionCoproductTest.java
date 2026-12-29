// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Co-products of the first delivery cannot finance its own startup. */
public final class FirstProductionCoproductTest {
    private static final String T = "target", C = "container", F = "filled", S = "spare";

    private static void require(boolean ok) {
        if (!ok) throw new AssertionError();
    }

    private static GraphRecipe<String> row(String name, String input, long amount, Map<String, Long> outputs) {
        return new GraphRecipe<>(name, name, List.of(new GraphRecipe.Slot<>(input, amount)), outputs);
    }

    private static boolean proposed(GraphCompiler<String> compiler, Map<String, Long> stock) {
        var budget = new PlanningBudget(0, 65536, () -> false);
        try (var check = FirstProduction.begin(compiler, T, stock, Set.of(), Set.of(), budget)) {
            if (check == null) return false;
            while (!check.step()) { }
            return check.blocked();
        } finally {
            require(budget.reservedBytes() == 0);
        }
    }

    private static boolean replay(List<GraphRecipe<String>> rows, Map<String, Long> stock, Set<String> free) {
        var budget = new PlanningBudget(0, 65536, () -> false);
        try (var proof = new FirstProduction.Replay<>(rows, T, stock, free, budget)) {
            proof.append(T);
            proof.append(F);
            proof.append(C);
            while (!proof.step()) { }
            return proof.rejectedOriginal();
        } finally {
            require(budget.reservedBytes() == 0);
        }
    }

    private static GraphRecipe<String> delivery(boolean first) {
        var output = new LinkedHashMap<String, Long>();
        if (first) output.put(T, 1L);
        output.put(C, 3L);
        output.put(T, 1L);
        return row("delivery", F, 3, output);
    }

    private static void compare(boolean first) {
        // Before any delivery, only fill can fire. Check the exact maximum number
        // of filled containers, including partial returns and a single large fill.
        for (long gain : List.of(1L, 3L)) for (long returned : List.of(0L, 1L)) {
            var fill = row("fill", C, 1 + returned, Map.of(F, gain, C, returned));
            var rows = new ArrayList<>(List.of(fill, delivery(first)));
            for (int order = 0; order < 2; order++) {
                var compiler = new GraphCompiler<>(rows);
                for (long empty = 0; empty <= 4; empty++) for (long ready = 0; ready <= 3; ready++) {
                    var stock = Map.of(C, empty, F, ready);
                    boolean blocked = ready + gain * Math.max(0, empty - returned) < 3;
                    require(replay(rows, stock, Set.of()) == blocked);
                    require(proposed(compiler, stock) == blocked);
                }
                Collections.reverse(rows);
            }
        }
    }

    private static void scope() {
        var fill = row("fill", C, 1, Map.of(F, 1L));
        var delivery = delivery(false);
        var pair = List.of(fill, delivery);
        var low = Map.of(C, 2L, S, 1L);
        require(replay(pair, low, Set.of()));
        for (var key : List.of(T, C, F)) require(!replay(pair, low, Set.of(key)));
        var oldTarget = Map.of(C, 2L, T, 1L);
        require(!proposed(new GraphCompiler<>(pair), oldTarget) && !replay(pair, oldTarget, Set.of()));

        // Even if the index omits a usable source, replay must see it. The
        // alternative delivery also produces a container before the target in map order.
        for (var extra : List.of(row("side", S, 1, Map.of(C, 1L)),
                row("bypass", S, 1, Map.of(F, 1L)), row("other", S, 1, delivery.outputs()))) {
            var rows = List.of(fill, delivery, extra);
            var partial = new GraphCompiler<>(rows,
                    Map.of(T, List.of(delivery), C, List.of(delivery), F, List.of(fill)));
            require(!proposed(partial, low) && !replay(rows, low, Set.of()));
        }

        // A single configuration can cover a whole push. A reusable token's
        // logical return is not a machine output. Neither admits a per-run debit.
        for (boolean reusable : List.of(false, true)) {
            var slot = new GraphRecipe.Slot<>(C, 1, 0, true, reusable);
            var configured = new GraphRecipe<>("configured", "configured", List.of(slot),
                    reusable ? Map.of(F, 1L, C, 1L) : Map.of(F, 1L));
            var rows = List.of(configured, delivery);
            require(!proposed(new GraphCompiler<>(rows), low) && !replay(rows, low, Set.of()));
        }
        var virtual = new GraphRecipe<>("virtual", "virtual",
                List.of(new GraphRecipe.Slot<>(T, 1, 0, true, true)), Map.of(T, 1L, C, 1L));
        require(!replay(List.of(fill, delivery, virtual), low, Set.of()));
    }

    public static void main(String[] args) {
        compare(false);
        compare(true);
        scope();
    }
}
