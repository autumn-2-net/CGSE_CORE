// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;

/** A request key can signal an ordinary adapter failure on an avoidable extra
 * lookup. Only trigger after the phase completed in the actual planning entry. */
public final class PaidWordReadTest {
    private static String at;
    private static boolean touched;
    private static final class Item {
        final String id;
        Item(String id) { this.id = id; }

        @Override public int hashCode() {
            if (!touched && id.equals("plate") && (at.equals("verifyCandidate") || at.equals("verifyShortage"))) {
                var st = Thread.currentThread().getStackTrace();
                for (int i = 1; i < st.length; i++) {
                    if (!st[i].getClassName().equals(GraphPlanningWork.class.getName()) ||
                        !st[i].getMethodName().equals(at) ||
                        !st[i-1].getClassName().equals(SequenceSummary.class.getName()) ||
                        !st[i-1].getMethodName().equals("delta")) continue;
                    touched = true;
                    throw new IllegalStateException("post-check target read " + st[i]);
                }
            }
            return id.hashCode();
        }
        @Override public boolean equals(Object other) {
            if (!touched && this == other && id.equals("plate") && at.equals("sameWitness")) {
                for (var f : Thread.currentThread().getStackTrace()) {
                    if (!f.getClassName().equals(PlanRetention.class.getName()) || !f.getMethodName().equals(at)) continue;
                    touched = true;
                    throw new IllegalStateException("same target is already identical");
                }
            }
            return other instanceof Item item && id.equals(item.id);
        }
        @Override public String toString() { return id; }
    }

    public static void main(String[] args) {
        for (String mode : args.length == 0 ? "normal normalold force forceold bill billold labels labelsold copy".split(" ") : args)
            sample(mode);
    }

    private static void sample(String mode) {
        touched = false;
        boolean shortfall = mode.startsWith("bill") || mode.startsWith("labels");
        boolean force = mode.startsWith("force") || mode.startsWith("labels");
        at = mode.startsWith("labels") || mode.startsWith("copy") ? "sameWitness" :
                shortfall ? "verifyShortage" : "verifyCandidate";
        var ore = new Item("ore");
        var plate = new Item("plate");
        var press = new GraphRecipe<>("press", "press", List.of(new GraphRecipe.Slot<>(ore, 1)), Map.of(plate, 1L));
        var c = new GraphCompiler<>(List.of(press));
        var b = new PlanningBudget(0, 1_000_000, 1_000_000, 0, 16L << 20, () -> false, () -> 1L, !mode.endsWith("old"));
        var owner = new GraphPlanningWork<>(c, plate, 1, shortfall ? Map.of() : Map.of(ore,1L),false,force,b);
        try {
            while (!owner.step()) {}
            var result = owner.result();
            if (shortfall) {
                if (!PlanRetention.preview(result) || !result.missing().equals(Map.of(ore,1L)))
                    throw new AssertionError("lost bill " + result.result());
            } else if (!result.feasible()) throw new AssertionError("lost paid plan " + result.result());
            PlanVerifier.verify(result.fundedForVerification());
            if (mode.startsWith("copy")) {
                var copy = result.withSeedOptimality(new GraphPlan.SeedOptimality(0,0,true,true,false));
                if (!PlanRetention.sameWitness(result, copy)) throw new AssertionError("metadata copy changed word");
            }
        } finally {
            owner.close();
            if (b.reservedBytes()!=0) throw new AssertionError("leak " + b.reservedBytes());
        }
    }
}
