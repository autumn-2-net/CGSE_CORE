// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;

public final class ConservationCacheScopeTest {
    private static final class Key {
        private final GraphCompiler<Key> compiler;
        private final int id;
        Key(GraphCompiler<Key> compiler, int id) { this.compiler = compiler; this.id = id; }

        private void checkLock() {
            if (Thread.holdsLock(compiler) || Thread.holdsLock(compiler.conservation))
                throw new AssertionError("material under cache monitor");
        }

        @Override public int hashCode() { checkLock(); return id; }
        @Override public boolean equals(Object other) {
            checkLock();
            return other instanceof Key key && id == key.id;
        }
    }

    private static PlanningBudget budget(long writes, AtomicBoolean cancelled) {
        var b = new PlanningBudget(0, 1, 1, writes, 1L << 20, cancelled::get, System::nanoTime);
        b.charge(1);
        b.compilationCharge(1);
        return b;
    }

    private static void drive(PlanningBudget b, ConservationCache<Key>.Probe lookup) {
        boolean done;
        do {
            long mark = b.serviceTicks();
            done = CountFrontierChecks.visit(b, 1, lookup::step);
            check(b.serviceTicks() - mark <= PlanningBudget.WORK_SCALE + PlanningBudget.Operation.SCAN.ticks);
        } while (!done);
        check(b.searchWork() == 1 && b.compilationWork() == 1 && b.cacheAccessWork() > 0 && b.reservedBytes() == 0);
    }

    private static void check(boolean ok) {
        if (!ok) throw new AssertionError();
    }

    public static void main(String[] args) {
        var compiler = new GraphCompiler<Key>(List.of());
        var cache = compiler.conservation;
        var a = new Key(compiler, 1);
        var stop = new AtomicBoolean();
        var b = budget(1_000_000, stop);
        var names = new ArrayList<String>();
        for (int i = 0; i < 2048; i++) names.add("source" + i);
        var scope = new LinkedHashSet<>(names);
        try (var marker = cache.lookup(a, scope, b); var stale = cache.lookup(a, scope, b)) {
            drive(b, marker);
            drive(b, stale);
            check(compiler.cacheMetrics().caches().get("conservation_basis").entries() == 1);
        }
        scope.clear();
        Collections.reverse(names);
        scope.addAll(names);
        try (var request = cache.lookup(a, scope, b)) {
            drive(b, request);
            try (var copy = request.retain(List.of(a), ConservationCacheChecks.sparse(Collections.singletonList(new BigInteger[]{BigInteger.ONE})))) {
                check(copy != null);
                while (!copy.step(b)) {}
            }
        }
        b = budget(0, stop);
        try (var hit = cache.lookup(new Key(compiler, 1), scope, b)) {
            drive(b, hit);
            check(hit.basis() != null && !hit.overlap() && b.cachePreparationWork() == 0);
            check(b.cacheAccessWork() * PlanningBudget.WORK_SCALE >= (long) names.size() * PlanningBudget.Operation.SCAN.ticks);
        }
        scope.remove(names.get(0));
        scope.add("different");
        try (var miss = cache.lookup(a, scope, b)) {
            drive(b, miss);
            check(miss.basis() == null);
            check(compiler.cacheMetrics().caches().get("conservation_basis").entries() == 1);
        }
        b = budget(1_000_000, stop);
        try (var interrupted = cache.lookup(a, scope, b)) {
            while (b.reservedBytes() == 0)
                check(!CountFrontierChecks.visit(b, 1, interrupted::step));
            stop.set(true);
            interrupted.step();
            throw new AssertionError("lost cancellation");
        } catch (CancellationException expected) {
            check(b.reservedBytes() == 0 && compiler.cacheMetrics().caches().get("conservation_basis").entries() == 1);
        }
    }
}
