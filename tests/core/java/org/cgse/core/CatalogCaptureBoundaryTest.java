// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

/** Force a producer update just after its detached copy, not during traversal. */
public final class CatalogCaptureBoundaryTest {
    private static final class ReplaceOnce<T> extends CopyOnWriteArrayList<T> {
        private final AtomicBoolean edited = new AtomicBoolean();
        private final T next;
        ReplaceOnce(List<T> initial, T next) {
            super(initial);
            this.next = next;
        }
        @Override public Object[] toArray() {
            Object[] before = super.toArray();
            if (edited.compareAndSet(false, true)) set(0, next);
            return before;
        }
    }

    private static void check(boolean ok, String what) {
        if (!ok) throw new AssertionError(what);
    }
    private static PlanningBudget budget() { return new PlanningBudget(0, 100_000, () -> false); }
    private static CapturedRecipe.Input<String> input(String... materials) {
        var options = new ArrayList<CapturedRecipe.Candidate<String>>();
        for (String value : materials)
            options.add(new CapturedRecipe.Candidate<>(new CapturedRecipe.Amount<>(value, 1), null, false));
        return new CapturedRecipe.Input<>(1, options);
    }
    private static CapturedRecipe<String> recipe(List<CapturedRecipe.Input<String>> sources, boolean bounded) {
        return new CapturedRecipe<>(sources, List.of(new CapturedRecipe.Amount<>("T", 1)), false, bounded);
    }
    private static CapturedCatalog.Entry<String> entry(String id, String key, boolean incomplete) {
        return new CapturedCatalog.Entry<>(id,id,recipe(List.of(input(key)),incomplete));
    }

    private static void variantCounts() {
        var inputs = new ReplaceOnce<>(List.of(input("A","B")), input("A"));
        var rule = recipe(inputs, false);
        check(inputs.edited.get(), "no producer edit");
        try (var domain = rule.domain(budget())) {
            System.out.println("size=" + rule.size() + " frozen=" + domain.size());
            check(domain.size().equals(BigInteger.TWO) && rule.size() == 2,
                    "candidate radix from a different input generation");
        }
    }

    private static void completeness() {
        var original = entry("r", "A", true);
        var source = new ReplaceOnce<>(List.of(original), entry("r", "B", false));
        var catalog = new CapturedCatalog<>(source);
        check(source.edited.get(), "no provider edit");
        var request = catalog.plan("T",1,Map.of("B",1L),false,true,budget());
        var control = new CapturedCatalog<>(List.of(original)).plan("T",1,Map.of("B",1L),false,true,budget());
        System.out.println("actual=" + request.coverage() + " result=" + request.plan().status() +
                           " stable=" + control.coverage() + " result=" + control.plan().status());
        check(!control.coverage().complete(), "test control must stay partial");
        check(!request.coverage().complete() && control.plan().status().equals(request.plan().status()),
                "an incomplete recipe was promoted by a later provider revision");
    }

    private static void duplicate() {
        var old = entry("r", "A", false);
        var source = new ReplaceOnce<>(List.of(old, old), entry("s", "B", false));
        try {
            new CapturedCatalog<>(source);
            throw new AssertionError("the frozen catalog contains two r identifiers");
        } catch (IllegalArgumentException expected) {
            check(source.edited.get() && expected.getMessage().contains("Duplicate"), "wrong validation branch");
        }
    }

    private static void prepared(boolean warm) throws Exception {
        var rule = new GraphRecipe<>("r", "r", List.of(new GraphRecipe.Slot<>("A",1)),Map.of("T",1L));
        var prepared = new PreparedCatalog<>(List.of(rule),Map.of());
        try (var scheduler = new PlanningScheduler(1, 1, 64, 10_000_000L)) {
            if (warm) scheduler.submit(prepared.build(budget()),budget()).get(5, TimeUnit.SECONDS);
            var outer = budget();
            outer.cancel();
            try {
                scheduler.submit(prepared.build(budget()), outer).get(5, TimeUnit.SECONDS);
                throw new AssertionError("cancelled scheduler account ignored; warm=" + warm);
            } catch (CancellationException ok) {
                System.out.println("separate budget cancelled, warm=" + warm);
            } catch (ExecutionException stopped) {
                if (!(stopped.getCause() instanceof CancellationException)) throw stopped;
            }
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 0) args = new String[]{"variants","coverage","duplicate","cold","warm"};
        for (String name : args) switch (name) {
            case "variants" -> variantCounts();
            case "coverage" -> completeness();
            case "duplicate" -> duplicate();
            case "cold" -> prepared(false);
            case "warm" -> prepared(true);
            default -> throw new IllegalArgumentException(name);
        }
    }
}
