// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.util.HashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;

/** Optional request-local, exclusive accounting. Marks belong to a call, not to a cursor. */
final class AlgorithmTrace {
    private final PlanningBudget budget;
    private final ConcurrentHashMap<String, Service> services = new ConcurrentHashMap<>();
    private final ReferenceQueue<Object> retired = new ReferenceQueue<>();
    private final HashMap<Identity, String> sources = new HashMap<>();

    // A plan's equality may traverse the whole graph. Two equal candidates
    // can also have different producers. Do not retain superseded plans.
    private static final class Identity extends WeakReference<Object> {
        private final int hash;

        Identity(Object object, ReferenceQueue<Object> queue) {
            super(object, queue);
            hash = System.identityHashCode(object);
        }

        @Override public int hashCode() { return hash; }

        @Override public boolean equals(Object other) {
            if (this == other) return true;
            Object x = get();
            return x != null && other instanceof Identity key && key.refersTo(x);
        }
    }

    synchronized void attribute(Object value, String source) {
        for (var ref = retired.poll(); ref != null; ref = retired.poll()) sources.remove(ref);
        if (value != null && source != null) sources.put(new Identity(value, retired), source);
    }

    synchronized String source(Object value) {
        return value == null ? null : sources.get(new Identity(value, null));
    }

    AlgorithmTrace(PlanningBudget budget) { this.budget = budget; }

    private static final class Service {
        final String name;
        final LongAdder ticks = new LongAdder(), calls = new LongAdder(), cpu = new LongAdder();
        final LongAdder[] events = new LongAdder[AlgorithmEvent.values().length];

        Service(String name) {
            this.name = name;
            java.util.Arrays.setAll(events, i -> new LongAdder());
        }
    }

    Scope enter(String name) { return new Scope(services.computeIfAbsent(name, Service::new)); }

    void event(AlgorithmEvent event) {
        Scope scope = budget.currentAlgorithm();
        if (scope != null) scope.owner.events[event.ordinal()].increment();
    }

    final class Scope implements AutoCloseable {
        private final Service owner;
        private final Scope parent = budget.currentAlgorithm();
        private final long start = budget.threadTicks(), cpu = PlanningBudget.cpuNow();
        private long nested, nestedCpu;

        String name() { return owner.name; }

        private Scope(Service owner) {
            this.owner = owner;
            budget.currentAlgorithm(this);
        }

        @Override public void close() {
            if (budget.currentAlgorithm() != this) throw new IllegalStateException("Foreign algorithm scope");
            budget.currentAlgorithm(parent);
            long spent = budget.threadTicks() - start;
            long nanos = cpu < 0 ? 0 : Math.max(0, PlanningBudget.cpuNow() - cpu);
            owner.ticks.add(spent - nested);
            owner.calls.increment();
            owner.cpu.add(nanos - nestedCpu);
            if (parent != null) {
                parent.nested += spent;
                parent.nestedCpu += nanos;
            }
        }
    }
}
