// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** Evict an old request without calling its material key again under the shared monitor. */
public final class CatalogEvictionTest {
    static final class Key {
        final int id;
        GraphCompiler<Key> watched;
        int attempts;
        Key(int id) { this.id = id; }
        @Override public int hashCode() {
            if (watched != null && Thread.holdsLock(watched)) {
                attempts++;
                throw new IllegalStateException("expired material under compiler lock " + id);
            }
            return id;
        }
        @Override public String toString() { return "material" + id; }
    }
    static PlanningBudget budget(boolean next) {
        return new PlanningBudget(0, 1_000_000, 1_000_000, 8192, 64L << 20,
                () -> false, System::nanoTime, next);
    }
    static final Key R = new Key(1), T = new Key(2), DUMMY = new Key(3);

    static void run(String arg) {
        String mode = arg.replace("old", "").replace("Control", "");
        boolean next = !arg.endsWith("old");
        int cap = switch (mode) {
            case "basis" -> 8;
            case "closure", "graph", "search" -> 16;
            case "cutoff", "catalog" -> 32;
            default -> throw new IllegalArgumentException(arg);
        };
        String cache = switch (mode) {
            case "basis" -> "conservation_basis";
            case "catalog" -> "count_catalog";
            case "cutoff" -> "closure_cutoff";
            default -> "count_closure";
        };
        var recipe = new GraphRecipe<>("make", "make", List.of(new GraphRecipe.Slot<>(R, 1)), Map.of(T, 1L));
        var compiler = new GraphCompiler<>(mode.equals("graph") ? List.of(recipe,
                new GraphRecipe<>("alt", "alt", List.of(new GraphRecipe.Slot<>(R, 1),
                        new GraphRecipe.Slot<>(T, 1)), Map.of(T, 2L))) : List.of(recipe));
        Key retired = new Key(100);
        try {
            for (int i = 0; i <= cap; i++) {
                var b = budget(next);
                Key key = i == 0 ? retired : new Key(100 + i);
                if (i == cap) {
                    var before = compiler.cacheMetrics().caches().get(cache);
                    if (before.entries() != cap) throw new AssertionError("wrong prefill " + before);
                    if (!arg.contains("Control")) retired.watched = compiler;
                }
                if (mode.equals("basis")) {
                    compiler.conservationBasis(key, Set.of());
                } else if (mode.equals("catalog")) {
                    for (int pass = 0; pass < (i == 0 ? 2 : 1); pass++) {
                        try (var model = RecipeCountModel.forBounds(compiler, T, 1, Map.of(R, 1L), Map.of(),
                                Set.of(key), Set.of(), b)) {
                            if (model == null || model.constraints.size() != 2) throw new AssertionError("count model");
                        }
                    }
                } else if (mode.equals("graph") && i == cap) {
                    var work = new GraphPlanningWork<>(compiler, T, 1, Map.of(DUMMY, 1L), false, true, b);
                    try {
                        while (!work.step()) {}
                        var result = work.result();
                        if (result.feasible() || !Map.of(R, BigInteger.ONE).equals(result.missingExact()))
                            throw new AssertionError("lost exact supply witness");
                    } finally { work.close(); }
                } else if (mode.equals("search") && i == cap) {
                    try (var work = new IntegerCountSearch<>(compiler, T, 1, Map.of(R, 1L), Map.of(),
                            Set.of(), Set.of(), false, false, b, System.nanoTime())) {
                        while (!work.step(null)) {}
                        var result = work.result();
                        if (result == null || !result.feasible()) throw new AssertionError("missing paid word");
                        PlanVerifier.verify(result);
                        PlanVerifier.verifyRuntimeInventory(result);
                    }
                } else {
                    boolean cutoff = mode.equals("cutoff");
                    var closure = compiler.countClosure(T, Set.of(key), Set.of(), cutoff ? 1 : 8192, 8192, b);
                    if (cutoff != (closure == null)) throw new AssertionError("wrong cutoff");
                }
                if (b.reservedBytes() != 0) throw new AssertionError("leak");
            }
            var now = compiler.cacheMetrics().caches().get(cache);
            if (now.entries() != cap || now.evictions() < 1 || retired.attempts != 0)
                throw new AssertionError("obsolete key or over-cap residency " + now);
        } finally {
        }
    }

    public static void main(String[] args) {
        if (args.length == 0)
            args = ("basisControl closureControl cutoffControl catalogControl graphControl searchControl " +
                    "basis closure cutoff catalog graph search graphold searchold").split(" ");
        for (String arg : args) run(arg);
    }
}
