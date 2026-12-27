// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.Supplier;

/** The edit publishes an entire new list/set, never a transient partial one. */
public final class CohortSnapshotBoundaryTest {
    private static final Supplier<Integer> LEFT = () -> 1;
    private static final Supplier<Integer> RIGHT = () -> 2;

    private static final class Tasks extends CopyOnWriteArrayList<Supplier<Integer>> {
        private final AtomicInteger sizes = new AtomicInteger();
        private final boolean grow;
        Tasks(boolean grow) {
            super(List.of(LEFT, RIGHT));
            this.grow = grow;
        }
        @Override public Supplier<Integer> get(int index) {
            var value = super.get(index);
            if (!grow && index == 0) replaceAll(old -> old == LEFT ? () -> 10 : () -> 20);
            return value;
        }
        @Override public int size() {
            int count = super.size();
            if (grow && sizes.incrementAndGet() == 2) add(() -> 3);
            return count;
        }
    }

    private static void partition(boolean steal, boolean grow) throws Exception {
        var tasks = new Tasks(grow);
        int workers = grow ? 1 : 2;
        var work = new PlanningScheduler.Work<List<Integer>>() {
            private CompletableFuture<List<Integer>> result;
            @Override public boolean advance(PlanningScheduler.Slice slice) {
                if (result != null) return result.isDone();
                result = steal ? slice.forkStealing(PlanningBudget.Phase.BUILD, tasks) : slice.fork(tasks);
                return false;
            }
            @Override public CompletableFuture<?> waitingFor() { return result; }
            @Override public List<Integer> result() { return result.join(); }
        };
        try (var scheduler = new PlanningScheduler(workers, 1, 64, 10_000_000L)) {
            try {
                var answer = scheduler.submit(work, new PlanningBudget(0, 100_000, () -> false)).get(5, TimeUnit.SECONDS);
                System.out.println("steal=" + steal + " grow=" + grow + " result=" + answer);
                if (!answer.equals(List.of(1, 2)) && (grow || !answer.equals(List.of(10, 20))))
                    throw new AssertionError("unstable or over-capacity partition snapshot");
            } catch (ExecutionException rejected) {
                if (!grow || !(rejected.getCause() instanceof IllegalArgumentException)) throw rejected;
            }
        }
    }

    private static final class Roots extends AbstractSet<String> {
        private final AtomicReference<Set<String>> value = new AtomicReference<>(Set.of("old"));
        private final Set<String> next = new LinkedHashSet<>();
        private Set<String> copied;
        Roots() {
            for (int i = 0; i < 2048; i++) next.add("root" + i);
        }
        @Override public boolean isEmpty() { return false; }
        @Override public int size() { return value.getAndSet(next).size(); }
        @Override public Iterator<String> iterator() { return (copied = value.get()).iterator(); }
        @Override public Object[] toArray() { return (copied = value.get()).toArray(); }
    }

    private static void roots() {
        var budget = new PlanningBudget(0, 100_000, 256, () -> false, System::nanoTime);
        var input = new Roots();
        try (var domain = new GraphCompiler<String>(List.of()).beginDomain("T", input, GraphMode.ACYCLIC, budget)) {
            if (input.copied == null) throw new AssertionError("roots not captured");
            if (input.copied.contains("old")) return;
            // The new snapshot is at least 2048 references. This budget
            // cannot retain it even at one byte per reference.
            System.out.println("roots=" + input.copied.size() + " held=" + budget.reservedBytes());
            throw new AssertionError("retained the updated roots on the old size reservation");
        } catch (PlanningBudget.Exhausted stopped) {
            if (stopped.limit() != PlanningBudget.Limit.MEMORY_LIMIT) throw stopped;
        } finally {
            if (budget.reservedBytes() != 0) throw new AssertionError("unbalanced constructor ownership");
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 0) args = new String[]{"fork", "steal", "growth", "roots"};
        for (String test : args) switch (test) {
            case "fork" -> partition(false, false);
            case "steal" -> partition(true, false);
            case "growth" -> partition(true, true);
            case "roots" -> roots();
            default -> throw new IllegalArgumentException(test);
        }
    }
}
