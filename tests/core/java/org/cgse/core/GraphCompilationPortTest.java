// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;

/** Public compiler continuations must be preemptible within a wide recipe. */
public final class GraphCompilationPortTest {
    private record Key(int id) {
        static int hashes;
        @Override public int hashCode() { hashes++; return id; }
    }

    private static void check(boolean ok) {
        if (!ok) throw new AssertionError();
    }

    public static void main(String[] args) {
        var goal = new Key(-1);
        var keys = new LinkedHashSet<Key>();
        var inputs = new ArrayList<GraphRecipe.Slot<Key>>();
        var outputs = new LinkedHashMap<Key, Long>();
        outputs.put(goal, 1L);
        for (int i = 0; i < 4096; i++) {
            var key = new Key(i);
            keys.add(key);
            inputs.add(new GraphRecipe.Slot<>(key, 1));
            outputs.put(key, 1L);
        }
        var wide = new GraphRecipe<>("wide", "wide", inputs, outputs);
        var graph = new GraphCompiler<>(List.of(wide));
        for (var more : List.of(Set.<Key>of(), keys)) {
            var b = new PlanningBudget(0, 1_000_000, 2048, () -> false, System::nanoTime);
            Key.hashes = 0;
            try (var work = graph.begin(goal, more, Map.of(), Set.of(), b)) {
                while (!work.step()) {}
                throw new AssertionError("Compiled beyond the memory limit");
            } catch (PlanningBudget.Exhausted stop) {
                check(stop.limit() == PlanningBudget.Limit.MEMORY_LIMIT);
                check(Key.hashes < keys.size() && b.reservedBytes() == 0);
            }
        }
        var cancel = new AtomicBoolean();
        for (var abort : List.of(true, false)) {
            cancel.set(false);
            var b = new PlanningBudget(0, 1_000_000, 1_000_000, 0, 32L << 20, cancel::get, System::nanoTime);
            try (var work = graph.begin(goal, Map.of(), Set.of(), b)) {
                Key.hashes = 0;
                while (true) {
                    long before = b.compilationWork();
                    boolean finished = work.step();
                    check(b.compilationWork() - before <= 1);
                    if (abort && Key.hashes > keys.size() / 2) cancel.set(true);
                    if (finished) break;
                }
                var components = work.result().regions();
                check(!abort && components.size() == 1 && components.get(0).cyclic() &&
                        components.get(0).recipes().equals(List.of(wide)));
            } catch (CancellationException e) {
                check(abort && Key.hashes < keys.size());
            }
            check(b.reservedBytes() == 0);
        }
    }
}
