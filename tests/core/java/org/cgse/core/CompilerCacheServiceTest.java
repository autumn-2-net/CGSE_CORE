// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;

/** Exact immutable products may be read even with both order ledgers full. */
public final class CompilerCacheServiceTest {
    private static void check(boolean test, String message) {
        if (!test) throw new AssertionError(message);
    }

    private static PlanningBudget fresh() { return new PlanningBudget(0, 1_000_000, () -> false); }

    private static GraphCompiler<Integer> chain(int n) {
        var recipes = new ArrayList<GraphRecipe<Integer>>();
        for (int i = 1; i <= n; i++)
            recipes.add(new GraphRecipe<>("r" + i, "r" + i, List.of(new GraphRecipe.Slot<>(i - 1, 1)), Map.of(i, 1L)));
        return new GraphCompiler<>(recipes);
    }

    private static void hits() {
        var compiler = chain(128);
        var graph = compiler.compile(128, Map.of(), Set.of(), fresh());
        var closure = compiler.countClosure(128, Set.of(23), Set.of("r4"), fresh());
        compiler.demandProgram(graph, fresh());
        var program = compiler.demandProgram(graph, fresh());
        check(closure != null && program != null, "missing cold product");
        var cancel = new AtomicBoolean();
        var b = new PlanningBudget(0, 1, 1, 0, 1, cancel::get, System::nanoTime);
        b.check();
        b.compilationCheck();
        long used = b.threadTicks();
        long service = b.serviceTicks();
        for (int i = 0; i < 16; i++) {
            check(compiler.compile(128, Map.of(), Set.of(), b) == graph, "compiled cache missed");
            check(compiler.countClosure(128, Set.of(23), Set.of("r4"), b) == closure, "closure missed");
            check(compiler.demandProgram(graph, b) == program, "demand cache missed");
            check(b.serviceTicks() > service, "no service receipt");
            service = b.serviceTicks();
        }
        check(used == b.threadTicks() && b.compilationWork() == 1 && b.searchWork() == 1, "charged a hit to solving");
        check(b.cacheAccessWork() > 0 && b.cacheManagementWork() == b.cacheAccessWork() &&
                b.cachePreparationWork() == 0 && b.peakBytes() == 0, "wrong cache account");
        System.out.println("48 hits; cache work=" + b.cacheManagementWork() + "; solve delta=" + (b.threadTicks() - used));
        cancel.set(true);
        for (Runnable operation : List.<Runnable>of(
                () -> compiler.compile(128, Map.of(), Set.of(), b),
                () -> compiler.countClosure(128, Set.of(23), Set.of("r4"), b),
                () -> compiler.demandProgram(graph, b))) {
            try { operation.run(); throw new AssertionError("cancelled hit"); }
            catch (CancellationException expected) {}
        }
    }

    private static void misses() {
        for (int size : new int[]{1, 17, 512}) {
            var amount = fresh();
            var fresh = chain(size);
            var cold = fresh.countClosure(size, Set.of(), Set.of(), amount);
            var warm = chain(size);
            warm.countClosure(size, Set.of(), Set.of("r1"), fresh());
            var exact = new PlanningBudget(0, 1, amount.compilationWork(), 0, 16L << 20, () -> false, System::nanoTime);
            var rebuilt = warm.countClosure(size, Set.of(), Set.of(), exact);
            check(exact.compilationWork() == amount.compilationWork() && exact.searchWork() == 0 &&
                    exact.cacheAccessWork() > 0 && exact.reservedBytes() == 0, "miss cost changed");
            check(cold.keys().equals(rebuilt.keys()) && cold.bindings().keySet().equals(rebuilt.bindings().keySet()),
                    "uncached selection differed");
            // A projection is neither an exact hit nor a certificate for the full closure.
            var projected = fresh();
            var subset = warm.countClosure(size, Set.of(), Set.of(), projected, Set.of(size - 1));
            check(projected.compilationWork() > 0 && subset.suppliedKeys() == 1 &&
                    subset.recipes().size() == 1 && subset != rebuilt, "free new closure");
        }
    }

    private static void turns() {
        var compiler = chain(512);
        var graph = compiler.compile(512, Map.of(), Set.of(), fresh());
        var b = fresh();
        compiler.demandProgram(graph, b);
        var q = new AnytimeQueue(b);
        q.add(new Object());
        q.add(new Object());
        try (var turn = q.select().begin()) {
            check(compiler.demandProgram(graph, b) == null && turn.yielded(), "an entire cache built on a short turn");
        } finally { q.finish(); }
        long paid = b.cachePreparationWork();
        var completed = compiler.demandProgram(graph, b);
        check(completed != null && paid < b.cachePreparationWork() && b.nodes() == 0, "preparation did not resume");
        check(b.cachePreparationWork() == 512 * 5 / 4, "repeated or skipped ports");
    }

    public static void main(String[] args) {
        hits();
        misses();
        turns();
    }
}
