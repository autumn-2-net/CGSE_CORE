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

    private static void callback() {
        if (monitor != null && Thread.holdsLock(monitor)) throw new AssertionError("material callback under lock");
        calls++;
    }

    private record Key(int id, int hash) {
        Key(int id) { this(id, id); }
        @Override public int hashCode() { callback(); return hash; }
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
            b.check();
            b.compilationCheck();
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

    public static void main(String[] args) {
        for (Field field : Field.values()) width(field);
        collision();
    }
}
