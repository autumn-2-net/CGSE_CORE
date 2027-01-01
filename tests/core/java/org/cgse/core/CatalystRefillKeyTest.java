// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.function.LongSupplier;

/** Optional equality failures after publication cannot replace a verified word or hide a control signal. */
public final class CatalystRefillKeyTest {
    enum Fault { NONE, LOOKUP, CANCEL, FATAL }

    private static final class Clock implements LongSupplier {
        final List<GraphPlanningWork<Key>> children = new ArrayList<>();
        final Fault fault;
        boolean expired;
        Throwable thrown;

        Clock(Fault fault) { this.fault = fault; }

        @Override public long getAsLong() {
            if (!expired && children.size() == 2 && children.get(1).latest().plan() != null) expired = true;
            return expired ? 1_000_000_000L : 0L;
        }

        void lookup() {
            if (!expired || thrown != null || fault == Fault.NONE) return;
            thrown = switch (fault) {
                case CANCEL -> new CancellationException("cancel");
                case FATAL -> new AssertionError("fatal");
                default -> new IllegalStateException("optional equality");
            };
            if (thrown instanceof Error fatal) throw fatal;
            throw (RuntimeException) thrown;
        }
    }

    private record Key(String id, Clock clock) {
        @Override public int hashCode() { return id.hashCode(); }
        @Override public boolean equals(Object other) {
            if (this == other) return true;
            if (clock != null) clock.lookup();
            return other instanceof Key key && id.equals(key.id);
        }
    }

    private static void probe(Fault fault) {
        var clock = new Clock(fault);
        var b = new PlanningBudget(1000, 1_000_000, 1_000_000, 8192, 64L << 20, () -> false, clock);
        var goal = new Key("C", null);
        var raw = new Key("R", clock);
        var owner = new CatalystPlanningWork<Key>(new CatalystPolicy(16, 10), b, policy -> {
            var input = clock.children.isEmpty() || fault == Fault.NONE ? raw : new Key("R", clock);
            var catalog = new GraphCompiler<>(List.of(new GraphRecipe<>("make", "make",
                    List.of(new GraphRecipe.Slot<>(input, 1)), Map.of(goal, 1L))));
            var g = new GraphPlanningWork<>(catalog, goal, 1, Map.of(), true, true, b).catalysts(policy);
            clock.children.add(g);
            return g;
        });
        try {
            Throwable error = null;
            try { while (!owner.step()) {} }
            catch (RuntimeException | Error f) { error = f; }
            if (!clock.expired || (clock.thrown == null) != (fault == Fault.NONE))
                throw new AssertionError("handoff not exercised " + fault, error);
            for (var child : clock.children) replay(child.latest().plan(), goal, raw);
            if (fault == Fault.CANCEL || fault == Fault.FATAL) {
                if (error != clock.thrown) throw new AssertionError("lost signal " + fault, error);
            } else {
                if (error != null) throw new AssertionError("lost verified bill", error);
                replay(owner.result(), goal, raw);
            }
        } finally {
            owner.close();
            if (b.reservedBytes() != 0) throw new AssertionError("leaked " + b.reservedBytes());
        }
    }

    private static void replay(GraphPlan<Key> p, Key goal, Key raw) {
        if (!goal.equals(p.target()) || p.amount() != 1 || p.status().executable() ||
                !p.missingExact().equals(Map.of(raw, BigInteger.ONE)))
            throw new AssertionError("wrong order");
        PlanVerifier.verify(p.fundedForVerification());
    }

    public static void main(String[] args) {
        for (Fault f : Fault.values()) probe(f);
    }
}
