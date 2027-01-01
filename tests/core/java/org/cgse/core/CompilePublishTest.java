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
        GraphCompiler<Key> armed;
        Key(String id, String fault) { this.id = id; this.fault = fault; }
        public int hashCode() {
            if (armed != null && !fired && fault != null && fault.startsWith("read")) fail();
            return id.hashCode();
        }

        // Publication reuses the checked key. Fail its real checkpoint after
        // topology admission, before any selected graph has been retained.
        boolean onCheckpoint() {
            if (armed != null && !fired && fault != null && !fault.startsWith("read")) {
                var caches = armed.cacheMetrics().caches();
                if (caches.get("topology").entries() > 0 && caches.get("compiled").entries() == 0) fail();
            }
            return false;
        }

        private void fail() {
            fired = true;
            if (fault.endsWith("cancel")) throw new CancellationException("cancel");
            if (fault.endsWith("limit")) {
                var limit = new PlanningBudget.Exhausted(PlanningStatus.Stop.TIMEOUT, "cache boundary");
                throw new IllegalArgumentException("wrapped by host", new CompletionException(limit));
            }
            if (fault.endsWith("fatal")) throw new CompletionException(new LinkageError("hard signal"));
            throw new IllegalStateException("optional compiler cache not available");
        }
        public String toString() { return id; }
    }

    public static void main(String[] args) {
        for (String mode : args.length == 0 ? new String[]{"clean", "direct", "read", "readcancel", "readfatal", "readlimit", "cancel", "fatal", "limit", "plan", "legacy",
                "bill"} : args) run(mode);
    }

    private static void run(String mode) {
        var raw = new Key("raw", null);
        var goal = new Key("goal", mode.equals("clean") ? null : mode);
        var part = new Key("part", null);
        var prepare = new GraphRecipe<>("prepare", "prepare", List.of(new GraphRecipe.Slot<>(raw, 1)), Map.of(part, 1L));
        var recipe = new GraphRecipe<>("make", "make", List.of(new GraphRecipe.Slot<>(part, 1)), Map.of(goal, 1L));
        var compiler = new GraphCompiler<>(List.of(prepare, recipe));
        var b = new PlanningBudget(0, 1_000_000, 1_000_000, 0, 64L << 20, goal::onCheckpoint,
                System::nanoTime);
        if (mode.equals("legacy")) {
            try (var domain = compiler.beginDomain(goal, Set.of(), GraphMode.ACYCLIC, b)) {
                while (!domain.step()) {}
                compiler = domain.result();
            }
        }
        if (!mode.startsWith("read")) goal.armed = compiler;
        try {
            if (mode.equals("plan") || mode.equals("legacy") || mode.equals("bill")) {
                boolean bill = mode.equals("bill");
                Map<Key, Long> stock = bill ? Map.of() : Map.of(raw, 1L);
                var answer = mode.equals("legacy") ?
                        GraphPlanner.plan(GraphMode.ACYCLIC, compiler, goal, 1, stock, Set.of(), Map.of(), false, true, b) :
                        new GraphPlanner<>(compiler).plan(goal, 1, stock, false, true, b);
                if (bill && !answer.missingExact().equals(Map.of(raw, java.math.BigInteger.ONE)))
                    throw new AssertionError("lost original deficit");
                PlanVerifier.verifyRuntimeInventory(bill ? answer.fundedForVerification() : answer);
            } else {
                var graph = compiler.compile(goal, Map.of(), Set.of(), b);
                if (graph.selected().get(goal) != recipe || graph.recipes().get("make") != recipe)
                    throw new AssertionError("damaged graph");
                boolean read = mode.startsWith("read");
                if (!read && goal.fired && compiler.cacheMetrics().caches().get("compiled").entries() != 0)
                    throw new AssertionError("failed publication admitted a graph");
                if (read) goal.armed = compiler;
                long before = b.compilationWork();
                var second = compiler.compile(goal, Map.of(), Set.of(), b);
                if (!graph.equals(second)) throw new AssertionError("recovery changed the graph");
                if (mode.equals("clean") && graph != second) throw new AssertionError("clean cache missed");
                if (!mode.equals("clean") && (graph == second || b.compilationWork() <= before))
                    throw new AssertionError("recovery skipped the real compilation");
                // A failed read cannot replace its unverified cache slot.
                var expected = read ? graph : second;
                long paid = b.threadTicks();
                if (compiler.cached(goal, Map.of(), Set.of()) != expected ||
                        compiler.compile(goal, Map.of(), Set.of(), b) != expected || b.threadTicks() != paid)
                    throw new AssertionError("cache did not recover");
            }
            if (mode.endsWith("cancel") || mode.endsWith("fatal") || mode.equals("readlimit"))
                throw new AssertionError("hard signal suppressed");
            if (goal.fired && !b.diagnostics().contains(mode.startsWith("read") ? "compiled_cache_read" : "compiled_cache_write"))
                throw new AssertionError("failed outside optional cache " + b.diagnostics());
        } catch (PlanningBudget.Exhausted stop) {
            if (!mode.equals("readlimit") || stop.limit() != PlanningStatus.Stop.TIMEOUT) throw stop;
        } catch (CancellationException | LinkageError | CompletionException problem) {
            Throwable cause = PlanRetention.cause(problem);
            if (!(mode.endsWith("cancel") && cause instanceof CancellationException) &&
                    !(mode.endsWith("fatal") && cause instanceof LinkageError)) throw problem;
        } finally {
            if (goal.fired == mode.equals("clean")) throw new AssertionError("inactive cache fault " + mode);
            if (b.reservedBytes() != 0 || compiler.cacheMetrics().activeSearches() != 0)
                throw new AssertionError("compile owner leak");
        }
    }
}
