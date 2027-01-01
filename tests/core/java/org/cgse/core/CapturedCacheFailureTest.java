// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletionException;

import static java.math.BigInteger.*;
import static org.cgse.core.CapturedRecipe.*;

/** A previously valid host object stops supporting equality or hashing. */
public final class CapturedCacheFailureTest {
    private static final class Key {
        final int id;
        RuntimeException fault;

        Key(int id) { this.id = id; }
        @Override public int hashCode() {
            if (fault != null) throw fault;
            return id;
        }
        @Override public boolean equals(Object other) {
            if (fault != null) throw fault;
            return other instanceof Key key && id == key.id;
        }
    }

    private static final StateFamily<Key> STABLE = new StateFamily<>() {
        public String id() { return "stable"; }
        public boolean accepts(Key key) { return key.id == 2; }
        public long capacity(Key key) { return accepts(key) ? Long.MAX_VALUE : 0; }
        public Key nominalAfterOne(Key key) { return key; }
    };

    private static PlanningBudget account() {
        var b = new PlanningBudget(0, 100_000, 100_000, 8192, 4L << 20, () -> false, () -> 0L);
        b.enableMetrics();
        return b;
    }

    private static Input<Key> input(int id, StateFamily<Key> family) {
        var key = new Key(id);
        return new Input<>(1, List.of(new Candidate<>(new Amount<>(key, 1),
                family == null ? null : key, false, false, family)));
    }

    @SafeVarargs
    private static CapturedCatalog.Entry<Key> entry(String name, int output, Input<Key>... slots) {
        return new CapturedCatalog.Entry<>(name, name, new CapturedRecipe<>(
                List.of(slots), List.of(new Amount<>(new Key(output), 1)), false, false));
    }

    private static void solve(CapturedCatalog<Key> catalog, Key current, boolean stale) {
        var b = account();
        var stock = Map.of(new Key(1), 1L, new Key(2), 1L);
        try (var work = catalog.begin(current, 1, stock, false, false, b)) {
            while (!work.step()) {}
            var result = work.result().plan();
            if (!result.status().executable() || b.searchWork() == 0 || b.compilationWork() == 0)
                throw new AssertionError(b.diagnostics());
            PlanVerifier.verify(result);
            PlanVerifier.verifyRuntimeInventory(result);
            if (stale && (!b.diagnostics().contains("declined_cache_read") ||
                    !b.diagnostics().contains("declined_cache_write"))) throw new AssertionError(b.diagnostics());
        } finally {
            if (b.reservedBytes() != 0) throw new AssertionError("retained state");
        }
    }

    private static void support() {
        var catalog = new CapturedCatalog<>(List.of(entry("make", 0, input(1, null), input(2, STABLE)),
                entry("other", 3, input(4, null))));
        var previous = new Key(0);
        solve(catalog, previous, false);
        solve(catalog, previous, false);
        solve(catalog, new Key(0), false);
        if (catalog.stateSupportMetrics().hits() != 1) throw new AssertionError("cold support");
        previous.fault = new IllegalStateException("stale key");
        solve(catalog, new Key(0), true);
        for (var stop : List.of(new CancellationException(), new PlanChannel.Conflict(),
                new PlanningBudget.Exhausted(PlanningStatus.Stop.MEMORY_LIMIT))) {
            previous.fault = new CompletionException(stop);
            try {
                solve(catalog, new Key(0), false);
                throw new AssertionError("swallowed terminal signal");
            } catch (RuntimeException ex) {
                if (ex != stop && ex != previous.fault) throw ex;
            }
        }
        previous.fault = null;
        solve(catalog, new Key(0), false);
        if (catalog.stateSupportMetrics().hits() != 2) throw new AssertionError("damaged prior hint");
    }

    // Two isomorphic stock components each need one of each key at
    // prices 2 and 3. Retiring the first pair must leave the second solvable.
    private static long components(boolean stale) {
        var b = account();
        var keys = List.of(new Key(1), new Key(2), new Key(3), new Key(4));
        var balance = new HashMap<Key, BigInteger>();
        try (var work = new CapturedStackMatching<>(balance, b)) {
            for (int i = 0; i < keys.size(); i += 2) {
                var a = keys.get(i);
                var z = keys.get(i + 1);
                balance.put(a, valueOf(5));
                balance.put(z, TEN);
                for (int p : List.of(2, 3)) {
                    var costs = Map.of(a, valueOf(p), z, valueOf(2L * p));
                    if (!work.add(costs.keySet(), ONE, TWO, new HashMap<>(), costs)) throw new AssertionError();
                }
            }
            boolean first = false;
            while (!work.step()) {
                if (!first && balance.get(keys.get(0)).signum() == 0 && balance.get(keys.get(1)).signum() == 0) {
                    first = true;
                    if (stale) keys.get(0).fault = new IllegalStateException("stale alias");
                }
            }
            if (!first || work.declined() != null || balance.values().stream().anyMatch(n -> n.signum() != 0) ||
                    b.diagnostics().contains("declined_cache_read") != stale) throw new AssertionError(b.diagnostics());
        }
        if (b.reservedBytes() != 0 || b.cacheAccessWork() == 0) throw new AssertionError("component accounting");
        return b.searchWork();
    }

    public static void main(String[] args) {
        support();
        if (components(true) <= components(false)) throw new AssertionError("recomputation escaped search");
    }
}
