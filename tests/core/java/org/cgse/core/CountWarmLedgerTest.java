// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;

/** The same transient sparse model should still fit after warming its immutable rows. */
public final class CountWarmLedgerTest {
    public static void main(String[] args) {
        for (String mode : args.length == 0 ? new String[]{"none", "room", "model", "one", "stock", "proved",
                "switch", "source"} : args) run(mode);
    }

    private static void run(String mode) {
        boolean structural = mode.equals("model") || mode.equals("one") || mode.equals("none");
        boolean source = mode.equals("source") || mode.equals("one");
        var raw = new GraphRecipe<>("make", "make", List.of(new GraphRecipe.Slot<>("R", 1)), Map.of("T", 1L));
        var compiler = new GraphCompiler<>(List.of(raw));
        Set<String> external = new LinkedHashSet<>();
        if (source) external.add("R");
        if (!mode.equals("none") && !mode.equals("one"))
            for (int i = external.size(); i < 256; i++) external.add("other" + i);
        external = Collections.unmodifiableSet(external);
        long bytes = (2560L << 10) + (mode.equals("room") ? 131072 : 32768);
        if (structural) {
            var measurement = new PlanningBudget(0, 1_000_000, () -> false);
            try (var model = RecipeCountModel.forBounds(new GraphCompiler<>(List.of(raw)), "T", 1,
                    source ? Map.of() : Map.of("R", 1L), Map.of(), external, Set.of(), measurement)) {
                if (model == null) throw new AssertionError("cold model declined");
                bytes = measurement.reservedBytes();
            }
            if (measurement.reservedBytes() != 0) throw new AssertionError("cold model leak");
        }
        for (int pass = 0; pass < 4; pass++) {
            boolean empty = mode.equals("proved") || mode.equals("switch") && (pass & 1) != 0 || source;
            Map<String, Long> stock = empty ? Map.of() : Map.of("R", 1L);
            var b = new PlanningBudget(0, 1_000_000, 1_000_000, 8192, bytes, () -> false, System::nanoTime);
            boolean success;
            if (structural) {
                try (var model = RecipeCountModel.forBounds(compiler, "T", 1, stock, Map.of(), external, Set.of(), b)) {
                    success = model != null && model.recipes.size() == 1 && model.keys.size() == 2
                            && model.constraints.size() == (source ? 1 : 2);
                }
            } else {
                try (var search = new IntegerCountSearch<>(compiler, "T", 1, stock, Map.of(), external, Set.of(),
                        false, false, b, System.nanoTime())) {
                    while (!search.step(null)) {}
                    var answer = search.result();
                    if (answer != null) {
                        PlanVerifier.verify(answer);
                        PlanVerifier.verifyRuntimeInventory(answer);
                    }
                    boolean feasible = source || !empty;
                    success = feasible ? answer != null && !search.infeasible() : answer == null && search.infeasible();
                }
            }
            if (b.reservedBytes() != 0) throw new AssertionError("workspace leak");
            if (!success) throw new AssertionError("same sparse material model declined at pass " + pass);
        }
    }
}
