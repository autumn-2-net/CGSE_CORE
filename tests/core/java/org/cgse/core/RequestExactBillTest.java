// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** The public request owns a verified bill before deciding whether to try a smaller quantity. */
public final class RequestExactBillTest {
    private static final class Key {
        final String id;
        final boolean fault;
        boolean fired;
        Key(String id, boolean fault) { this.id = id; this.fault = fault; }
        public int hashCode() {
            if (fault && !fired) {
                boolean materializing = false, consuming = false;
                for (var frame : Thread.currentThread().getStackTrace()) {
                    if (frame.getClassName().equals(GraphPlan.class.getName()) && frame.getMethodName().equals("missing"))
                        materializing = true;
                    if (frame.getClassName().equals(RequestPlanningWork.class.getName()) &&
                            frame.getMethodName().equals("consumeProbe")) consuming = true;
                }
                if (materializing && consuming) {
                    fired = true;
                    throw new IllegalStateException("bounded compatibility view not available");
                }
            }
            return id.hashCode();
        }
        public String toString() { return id; }
    }

    public static void main(String[] args) {
        for (String mode : args.length == 0 ? new String[]{"clean", "fixed", "full", "bounded", "acyclic",
                "fallback", "less", "capture", "boundedold", "acyclicold", "fallbackold"} : args) run(mode);
    }

    private static void run(String arg) {
        String mode = arg.replace("old", "");
        var raw = new Key("raw", !mode.equals("clean"));
        var goal = new Key("goal", false);
        var r = new GraphRecipe<>("make", "make", List.of(new GraphRecipe.Slot<>(raw, 1)), Map.of(goal, 1L));
        var compiler = new GraphCompiler<>(List.of(r));
        boolean fallback = mode.equals("fallback"), less = mode.equals("less");
        boolean bounded = mode.equals("bounded") || mode.equals("fixed") || mode.equals("clean") || less;
        boolean acyclic = mode.equals("acyclic");
        var b = new PlanningBudget(0, 1_000_000, 1_000_000, 0, 64L << 20, () -> false,
                System::nanoTime, !arg.endsWith("old"));
        Map<Key, Long> stock = less ? Map.of(raw, 1L) : Map.of();
        var request = new RequestPlanningWork<>(compiler, goal, 2, stock, Set.of(), null, false,
                !mode.equals("fixed"), "REPORT_MISSING_ITEMS", CatalystPolicy.MINIMAL, fallback, bounded,
                b, () -> false, ignored -> {});
        try {
            if (acyclic) request.graphMode(GraphMode.ACYCLIC);
            if (mode.equals("capture")) {
                var item = new CapturedRecipe.Candidate<>(new CapturedRecipe.Amount<>(raw, 1L), null, false);
                var recipe = new CapturedRecipe<>(List.of(new CapturedRecipe.Input<>(1, List.of(item))),
                        List.of(new CapturedRecipe.Amount<>(goal, 1L)), false, false);
                request.capturedCatalog(new CapturedCatalog<>(List.of(new CapturedCatalog.Entry<>("make", "make", recipe))));
            }
            try {
                if (fallback) request.limited(new PlanningBudget.Exhausted(PlanningBudget.Limit.SEARCH_LIMIT));
                else while (!request.advance(null)) {}
            } finally {
            }
            var answer = request.result();
            if (answer == null || answer.target() != goal || request.fallbackMode() != fallback)
                throw new AssertionError("missing request result");
            if (less && answer.feasible()) {
                if (answer.amount() != 1 || answer.result() != GraphPlan.Result.FEASIBLE_NOT_PROVEN_OPTIMAL)
                    throw new AssertionError("wrong smaller order");
            } else {
                if (answer.amount() != 2 || !answer.missingExact().equals(Map.of(raw, less ? BigInteger.ONE : BigInteger.TWO)))
                    throw new AssertionError("lost exact bill");
                if ((bounded || acyclic || fallback) && !answer.conditionalPreview())
                    throw new AssertionError("restricted bill was promoted to a global proof");
            }
            var funded = answer.feasible() ? answer : answer.fundedForVerification();
            PlanVerifier.verify(funded);
            PlanVerifier.verifyRuntimeInventory(funded);
            if (request.limited(new PlanningBudget.Exhausted(PlanningBudget.Limit.SEARCH_LIMIT)) != answer)
                throw new AssertionError("result replaced after publication");
        } finally {
            request.close();
            if (b.reservedBytes() != 0) throw new AssertionError("budget leak");
        }
    }
}
