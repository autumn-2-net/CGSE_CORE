// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;
import java.util.concurrent.CancellationException;

/** Exact selection keys can collide, outlive their order, or change while a reader yields. */
public final class GraphSelectionKeyTest {
    private static final int WIDTH = 512;
    private static Object monitor;
    private static int calls;
    private static RuntimeException injected;

    private static void callback() {
        if (monitor != null && Thread.holdsLock(monitor)) throw new AssertionError("material callback under lock");
        calls++;
    }

    private record Key(int id, int hash) {
        Key(int id) { this(id, id); }
        @Override public int hashCode() {
            callback();
            if (id == 2 && injected != null) {
                var failure = injected;
                injected = null;
                throw failure;
            }
            return hash;
        }
        @Override public boolean equals(Object other) {
            callback();
            return other instanceof Key key && id == key.id;
        }
    }

    private static GraphCompiler<Key> compiler() {
        var c = new GraphCompiler<>(List.of(new GraphRecipe<>("r", "make",
                List.of(new GraphRecipe.Slot<>(new Key(-1), 1)), Map.of(new Key(-2), 1L))));
        monitor = c;
        return c;
    }

    private static PlanningBudget budget() { return new PlanningBudget(0, 100_000, () -> false); }

    private static void check(boolean valid, String message) {
        if (!valid) throw new AssertionError(message);
    }

    private enum Field { ROOTS, FREE, EXCLUDED, SHARED }

    private static GraphCompilation<Key> begin(GraphCompiler<Key> c, Field field, PlanningBudget b) {
        var roots = new LinkedHashSet<Key>();
        var choices = new LinkedHashMap<Key, Integer>();
        var excluded = new LinkedHashSet<String>();
        for (int i = 1; i <= WIDTH; i++) {
            switch (field) {
                case ROOTS -> roots.add(new Key(i));
                case FREE, SHARED -> choices.put(new Key(i), 1);
                case EXCLUDED -> excluded.add("id" + i);
            }
        }
        Map<Key, Integer> decisions = field == Field.SHARED ?
                GraphSourceChoices.changed(GraphSourceChoices.retain(choices), new Key(1), 2) : choices;
        var work = c.begin(new Key(-2), roots, decisions, excluded, b);
        roots.clear();
        choices.clear();
        excluded.add("r");
        return work;
    }

    private static void width(Field field) {
        var c = compiler();
        GraphCompiler.Compiled<Key> graph;
        try (var cold = begin(c, field, budget())) {
            while (!cold.step()) {}
            graph = cold.result();
            check(graph.recipes().containsKey("r"), "lost input snapshot");
        }
        for (boolean cancel : List.of(true, false)) {
            var b = new PlanningBudget(0, 1, 1, 0, 1, () -> false, System::nanoTime);
            b.charge(1);
            b.compilationCharge(1);
            long used = b.threadTicks();
            var route = new AnytimeQueue.Route(new AnytimeQueue(b).add("read"), null);
            try (var work = begin(c, field, b)) {
                int steps = 0;
                for (;;) {
                    long start = b.serviceTicks();
                    calls = 0;
                    boolean done;
                    try (var grant = route.enter(1)) { done = work.step(); }
                    check(b.serviceTicks() - start <= PlanningBudget.Operation.SCAN.ticks && calls <= 8,
                            "unbounded key step " + field);
                    steps++;
                    if (done) {
                        check(!cancel && steps >= WIDTH && work.result() == graph, "wrong cached selection");
                        break;
                    }
                    if (cancel && steps == WIDTH / 2) {
                        b.cancel();
                        try { work.step(); throw new AssertionError("cancelled read resumed"); }
                        catch (CancellationException expected) { break; }
                    }
                }
            }
            check(b.threadTicks() == used && b.reservedBytes() == 0, "key lookup spent solver work");
        }
    }

    private static void grants() {
        var c = compiler();
        try (var cold = begin(c, Field.ROOTS, budget())) {
            while (!cold.step()) {}
        }
        int scan = PlanningBudget.Operation.SCAN.ticks;
        for (int ticks : new int[]{1, 3, 4, 5, 15, 16, 17, 31, 61, 64, 65, 127, 257}) {
            for (boolean partition : List.of(false, true)) {
                var b = budget();
                var outer = new AnytimeQueue.Route(new AnytimeQueue(b).add("owner"), null);
                var nested = new AnytimeQueue.Route(new AnytimeQueue(b).add("child"), outer);
                var receipt = new java.util.concurrent.atomic.AtomicLong(ticks);
                try (var work = begin(c, Field.ROOTS, b);
                     var visit = partition ? new WorkerVisit(64, 1_000_000_000L).beginPartition(b, ticks, receipt, null) : null;
                     var owner = outer.enter(partition ? 1_024 : ticks);
                     var child = nested.enter(1_024)) {
                    check(!work.step(), "large key completed before yielding");
                    int expected = partition ? 1 + Math.max(0, ticks - PlanningBudget.WORK_SCALE) / scan
                            : (ticks + scan - 1) / scan;
                    check(b.serviceTicks() == (long) expected * scan && b.threadTicks() == 0,
                            "wrong service for grant " + ticks + " partition " + partition + " used " + b.serviceTicks());
                }
                if (partition) check(receipt.get() == Math.max(0, ticks - b.serviceTicks()), "unused slice lost");
            }
        }
    }

    private static void failure() {
        var c = compiler();
        GraphCompiler.Compiled<Key> graph;
        try (var cold = begin(c, Field.ROOTS, budget())) {
            while (!cold.step()) {}
            graph = cold.result();
        }
        var stop = new CancellationException();
        for (boolean cancel : List.of(true, false)) {
            var b = budget();
            var owner = new AnytimeQueue.Route(new AnytimeQueue(b).add("lookup"), null);
            try (var work = begin(c, Field.ROOTS, b); var turn = owner.enter(512)) {
                calls = 0;
                injected = new IllegalStateException(cancel ? stop : null);
                try {
                    while (!work.step()) {}
                    check(!cancel && injected == null && b.compilationWork() > 0 && graph.equals(work.result()),
                            "failed read lost result");
                } catch (CancellationException failure) {
                    check(cancel && failure == stop && b.threadTicks() == 0 &&
                            b.serviceTicks() == (long) calls * PlanningBudget.Operation.SCAN.ticks, "charged unvisited decisions");
                } finally {
                    injected = null;
                }
            }
            check(b.reservedBytes() == 0, "failed read leaked");
            try (var warm = begin(c, Field.ROOTS, budget())) {
                while (!warm.step()) {}
                check(warm.result() == graph, "failed reader replaced cache");
            }
        }
    }

    private static void collision() {
        var c = compiler();
        var t = new Key(-2);
        var a = new Key(11, 1);
        var b = new Key(12, 1);
        var ab = new LinkedHashSet<>(List.of(a, b));
        var ba = new LinkedHashSet<>(List.of(b, a));
        var view = c.compile(t, Map.of(), Set.of(), budget());
        c.publish(t, ab, Map.of(a, 1), Set.of("Aa"), view);
        var old = c.cached(t, ab, Map.of(a, 1), Set.of("Aa"));
        check(old != null && c.cached(t, ba, Map.of(a, 1), Set.of("Aa")) == null, "root order");
        check(c.cached(t, ab, Map.of(b, 1), Set.of("Aa")) == null, "decision collision");
        check(c.cached(t, ab, Map.of(a, 1), Set.of("BB")) == null, "exclusion collision");
        try (var pending = c.begin(t, ab, Map.of(a, 1), Set.of("Aa"), budget())) {
            while (pending.ownerBudget().compilationWork() == 0) check(!pending.step(), "trusted foreign graph");
            c.publish(t, ab, Map.of(a, 1), Set.of("Aa"), view);
            var newer = c.cached(t, ab, Map.of(a, 1), Set.of("Aa"));
            while (!pending.step()) {}
            check(newer != old && c.cached(t, ab, Map.of(a, 1), Set.of("Aa")) == newer, "stale admission");
        }
        var base = GraphSourceChoices.retain(Map.of(a, 1, b, 1));
        var removed = GraphSourceChoices.changed(base, b, 0);
        var replaced = GraphSourceChoices.changed(GraphSourceChoices.changed(base, a, 2), a, 1);
        check(c.cached(t, ab, removed, Set.of("Aa")) != null, "mixed representations");
        check(base.equals(replaced) && !removed.equals(GraphSourceChoices.changed(base, a, 0)), "shared overlays");
    }

    private static void eviction() {
        var c = compiler();
        var publicView = new GraphCompiler.Compiled<Key>(Map.of(), Map.of(), List.of());
        for (int i = 0; i < 128; i++) c.publish(new Key(i, 1), Map.of(), Set.of(), publicView);
        var first = c.cached(new Key(0, 1), Map.of(), Set.of());
        c.publish(new Key(128, 1), Map.of(), Set.of(), publicView);
        check(first != null && c.cached(new Key(0, 1), Map.of(), Set.of()) == first, "lost most recent collision");
        check(c.cached(new Key(1, 1), Map.of(), Set.of()) == null, "eviction retained a stale collision");
        var stats = c.cacheMetrics().caches().get("compiled");
        check(stats.entries() == 128 && stats.weight() == 128 && stats.evictions() == 1, "wrong collision weight");
    }

    public static void main(String[] args) {
        for (Field field : Field.values()) width(field);
        collision();
        grants();
        failure();
        eviction();
    }
}
