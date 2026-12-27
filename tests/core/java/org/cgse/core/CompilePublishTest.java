// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;
import java.util.concurrent.*;

/** The direct API obtained the immutable graph before trying to publish an optional cache entry. */
public final class CompilePublishTest {
    private static final class Key {
        final String id;
        final String fault;
        boolean fired;
        Key(String id, String fault) { this.id = id; this.fault = fault; }
        public int hashCode() {
            if (!fired && fault != null) for (var frame : Thread.currentThread().getStackTrace()) {
                if (!frame.getClassName().equals(GraphCompiler.class.getName()) ||
                        !frame.getMethodName().equals(fault.startsWith("read") ? "cachedOwned" : "publishOwned")) continue;
                fired = true;
                if (fault.endsWith("cancel")) throw new CancellationException("cancel");
                if (fault.endsWith("fatal")) throw new CompletionException(new LinkageError("hard signal"));
                throw new IllegalStateException("optional compiler cache not available");
            }
            return id.hashCode();
        }
        public String toString() { return id; }
    }

    public static void main(String[] args) {
        for (String mode : args.length == 0 ? new String[]{"clean", "direct", "read", "readcancel", "readfatal", "cancel", "fatal", "plan", "legacy",
                "bill", "planold", "billold"} : args) run(mode);
    }

    private static void run(String arg) {
        String mode = arg.replace("old", "");
        var raw = new Key("raw", null);
        var goal = new Key("goal", mode.equals("clean") ? null : mode);
        var recipe = new GraphRecipe<>("make", "make", List.of(new GraphRecipe.Slot<>(raw, 1)), Map.of(goal, 1L));
        var compiler = new GraphCompiler<>(List.of(recipe));
        var b = new PlanningBudget(0, 1_000_000, 1_000_000, 0, 64L << 20, () -> false,
                System::nanoTime, !arg.endsWith("old"));
        try {
            if (mode.equals("plan") || mode.equals("legacy") || mode.equals("bill")) {
                boolean bill = mode.equals("bill");
                Map<Key, Long> stock = bill ? Map.of() : Map.of(raw, 1L);
                var answer = mode.equals("legacy") ?
                        GraphFallback.plan(compiler, goal, 1, stock, Set.of(), Map.of(), false, true, b) :
                        new GraphPlanner<>(compiler).plan(goal, 1, stock, false, true, b);
                if (bill && !answer.missingExact().equals(Map.of(raw, java.math.BigInteger.ONE)))
                    throw new AssertionError("lost original deficit");
                PlanVerifier.verifyRuntimeInventory(bill ? answer.fundedForVerification() : answer);
            } else {
                var graph = compiler.compile(goal, Map.of(), Set.of(), b);
                if (graph.selected().get(goal) != recipe || graph.recipes().get("make") != recipe)
                    throw new AssertionError("damaged graph");
                var second = compiler.compile(goal, Map.of(), Set.of(), b);
                if (!graph.equals(second) || compiler.cached(goal, Map.of(), Set.of()) != second)
                    throw new AssertionError("cache did not recover");
            }
            if (mode.endsWith("cancel") || mode.endsWith("fatal")) throw new AssertionError("hard signal suppressed");
        } catch (CancellationException | LinkageError | CompletionException problem) {
            Throwable cause = PlanRetention.cause(problem);
            if (!(mode.endsWith("cancel") && cause instanceof CancellationException) &&
                    !(mode.endsWith("fatal") && cause instanceof LinkageError)) throw problem;
        } finally {
            if (goal.fired == mode.equals("clean")) throw new AssertionError("inactive cache fault");
            if (b.reservedBytes() != 0 || compiler.cacheMetrics().activeSearches() != 0)
                throw new AssertionError("compile owner leak");
        }
    }
}
